package dev.mrwick.photosize

import android.app.Activity
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.OsConstants
import android.text.Editable
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.StyleSpan
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.GridView
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import dev.mrwick.files.Recents
import dev.mrwick.files.chooseFolder
import dev.mrwick.files.chosen
import dev.mrwick.files.disk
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
import dev.mrwick.ui.placeParts
import dev.mrwick.ui.setScreen
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

private const val LEAST_KB = 5
private const val MOST_KB = 10_000
private val SIZES = listOf(50_000L, 100_000L, 200_000L, 500_000L, 1_000_000L)

/** One photo at a time, because a weak phone does not have the memory for two. */
val worker: ExecutorService = Executors.newSingleThreadExecutor()

/** The photos that you chose. You choose a size, and the app makes each photo smaller than that. */
class PhotosActivity : Activity() {
    private class Item(val uri: Uri) {
        var name = ""
        var size = 0L // 0 until the photo is on the screen.
        var picture: Bitmap? = null
        var broken = false
        var full = false // It did not work, because the phone has no space.

        // For the size that you chose.
        var small: File? = null
        var done = false
        var saved: Uri? = null
    }

    private var items = emptyList<Item>()
    private var limit = 0L // 0 until you choose a size.
    @Volatile private var round = 0 // Goes up when you choose a size. The work for the last size then stops.
    private var saving = false
    private val adapter = Adapter()
    private lateinit var choices: List<Button> // As SIZES, and the last one is "Other".

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val uris = intent.chosen()
        // Android ended the app after you saved. The start screen shows the saved photos.
        if (uris.isEmpty() || state?.getBoolean("saved") == true) return finish()
        if (uris.size > MOST_PHOTOS) tell(getString(R.string.too_many, MOST_PHOTOS))
        items = uris.take(MOST_PHOTOS).map(::Item)
        setScreen(layoutInflater.inflate(R.layout.photos, null))
        placeParts(resources.configuration)
        title = resources.getQuantityString(R.plurals.photos, items.size, items.size)
        findViewById<TextView>(Ui.id.title).text = title
        findViewById<View>(Ui.id.back).setOnClickListener { finish() }
        val grid = findViewById<GridView>(R.id.grid)
        grid.adapter = adapter
        grid.setOnItemClickListener { _, _, place, _ -> items[place].saved?.let(::openPhoto) }
        choices = listOf(R.id.choices_1, R.id.choices_2).flatMap { id ->
            val row = findViewById<ViewGroup>(id)
            List(row.childCount) { row.getChildAt(it) as Button }
        }
        SIZES.forEachIndexed { i, size ->
            choices[i].text = sizeText(size)
            choices[i].setOnClickListener { choose(size) }
        }
        choices.last().setOnClickListener { askSize() }
        findViewById<View>(R.id.save).setOnClickListener { if (allSaved) finish() else if (needsFolder && folder == null) askFolder() else save() }
        findViewById<View>(R.id.share).setOnClickListener { share() }
        load()
        val last = state?.getLong("limit") ?: 0
        if (last > 0) choose(last) else refresh()
    }

    override fun onSaveInstanceState(out: Bundle) {
        super.onSaveInstanceState(out)
        out.putLong("limit", limit)
        out.putBoolean("saved", allSaved)
    }

    override fun onDestroy() {
        round++
        super.onDestroy()
    }

    override fun onConfigurationChanged(config: Configuration) {
        super.onConfigurationChanged(config)
        placeParts(config)
    }

    private fun tell(text: String) = Toast.makeText(applicationContext, text, Toast.LENGTH_LONG).show()

    // The screen

    private val ready get() = items.filter { it.small != null && !it.broken }
    private val finished get() = limit > 0 && items.all { it.broken || it.done && it.size > 0 }
    private val allSaved get() = finished && ready.isNotEmpty() && ready.all { it.saved != null }

    private fun refresh() {
        val other = limit > 0 && limit !in SIZES
        choices.forEachIndexed { i, button ->
            button.isSelected = if (i < SIZES.size) limit == SIZES[i] else other
            button.isEnabled = !saving
        }
        choices.last().text = if (other) getString(R.string.other_size, sizeText(limit)) else getString(R.string.other)
        for (id in listOf(R.id.choices_1, R.id.choices_2)) findViewById<View>(id).visibility = if (allSaved) View.GONE else View.VISIBLE
        findViewById<View>(R.id.share).visibility = if (allSaved) View.VISIBLE else View.GONE
        val message = message()
        findViewById<TextView>(R.id.message).run { // A screen reader says each new text.
            if (text.toString() == message.toString()) return@run
            // The button also changes after a save. If both change at once, a screen reader says only the button.
            if (allSaved) postDelayed({ text = message() }, 300) else text = message
        }
        findViewById<Button>(R.id.save).run {
            setText(if (saving) R.string.saving else if (allSaved) Ui.string.done else R.string.save)
            isEnabled = finished && !saving && ready.isNotEmpty()
            alpha = if (isEnabled) 1f else 0.4f
        }
        adapter.notifyDataSetChanged()
    }

    private fun message(): CharSequence {
        if (allSaved) return savedMessage()
        val broken = items.count { it.broken }
        val problem = if (items.any { it.full }) getString(R.string.full) + " " else if (broken > 0) resources.getQuantityString(R.plurals.broken, broken, broken) + " " else ""
        if (limit == 0L) return problem + getString(R.string.question)
        if (!finished) return getString(R.string.working)
        val left = items.count { it.small == null && !it.broken && !it.full }
        val tooSmall = if (left > 0) resources.getQuantityString(R.plurals.too_small, left, left, sizeText(limit)) + " " else ""
        return problem + tooSmall + when (ready.size) {
            0 -> ""
            items.size -> resources.getQuantityString(R.plurals.ready, items.size, sizeText(limit))
            else -> resources.getQuantityString(R.plurals.others_ready, ready.size, ready.size)
        }
    }

    /** One text with a bold first line, like the title of a card, so that a screen reader says it as one. */
    private fun savedMessage(): CharSequence {
        val count = ready.size
        val title = resources.getQuantityString(R.plurals.saved_title, count, count)
        val place = savedIn?.let { getString(R.string.saved_in, it) } ?: getString(R.string.saved_in_folder)
        return SpannableStringBuilder(title).apply {
            setSpan(StyleSpan(Typeface.BOLD), 0, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            append("\n").append(place).append(" ").append(resources.getQuantityString(R.plurals.tap_to_open, count))
        }
    }

    private inner class Adapter : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(place: Int) = items[place]
        override fun getItemId(place: Int) = place.toLong()
        override fun areAllItemsEnabled() = false
        override fun isEnabled(place: Int) = allSaved && items[place].saved != null // Before that, there is nothing to open.

        override fun getView(place: Int, old: View?, parent: ViewGroup): View {
            val item = items[place]
            val cell = old ?: layoutInflater.inflate(R.layout.cell, parent, false)
            val view = cell.findViewById<ImageView>(R.id.picture)
            if (item.picture == null) view.setImageResource(Ui.drawable.page_empty) else view.setImageBitmap(item.picture)
            val before = if (item.size > 0) sizeText(item.size) else ""
            val after = item.small?.let { sizeText(it.length()) }
            val problem = if (item.broken) getString(R.string.not_opened) else if (item.done && after == null) getString(R.string.not_smaller) else null
            cell.findViewById<TextView>(R.id.size).text = problem ?: if (after != null) getString(R.string.before_after, before, after) else before
            cell.contentDescription = if (problem == null && after != null) getString(R.string.spoken_after, item.name, before, after)
            else getString(R.string.spoken, item.name, problem ?: before)
            return cell
        }
    }

    // Read and shrink

    /** Copies the photo to a file, gives it to [action] and deletes it. Copies of all photos together could fill the phone. */
    private fun <T> withCopy(item: Item, action: (File) -> T): T {
        val copy = File.createTempFile("photo", null, cacheDir)
        try {
            contentResolver.openInputStream(item.uri)!!.use { from -> copy.outputStream().use { from.copyTo(it) } }
            return action(copy)
        } finally {
            copy.delete()
        }
    }

    private fun noSpace(error: Throwable) = generateSequence(error) { it.cause }.any { (it as? ErrnoException)?.errno == OsConstants.ENOSPC }

    /** Shows the photos. Each one appears when it is ready. */
    private fun load() = disk.execute {
        for (item in items) {
            if (isDestroyed) return@execute
            var name = nameOf(item.uri)
            var size = 0L
            var full = false
            val picture = try {
                withCopy(item) {
                    name = jpegName(name, dateOf(it))
                    size = it.length()
                    Photo(it).flat(WHOLE, 0, 40_000)
                }
            } catch (e: Exception) { // Not a photo, its app cannot give it, or no space.
                full = noSpace(e)
                null
            } catch (e: OutOfMemoryError) {
                null
            }
            runOnUiThread {
                item.name = name
                item.size = size
                item.picture = picture
                item.broken = picture == null
                item.full = full
                if (!isDestroyed) refresh()
            }
        }
    }

    private fun choose(size: Long) {
        limit = size
        val mine = ++round
        for (item in items) {
            item.small = null
            item.full = item.full && item.broken
            item.done = false
            item.saved = null
        }
        refresh()
        worker.execute {
            if (mine != round) return@execute
            val folder = File(cacheDir, "small")
            folder.deleteRecursively()
            folder.mkdirs()
            items.forEachIndexed { i, item ->
                if (mine != round) return@execute
                val to = File(folder, "$i.jpg")
                var full = false
                val small = try {
                    withCopy(item) { shrink(it, to, size) }
                } catch (e: Exception) { // Not a photo, or no space.
                    full = noSpace(e)
                    false
                } catch (e: OutOfMemoryError) {
                    false
                }
                runOnUiThread {
                    if (mine != round) return@runOnUiThread
                    item.small = to.takeIf { small }
                    item.full = item.full || full
                    item.done = true
                    refresh()
                }
            }
        }
    }

    private fun askSize() {
        val ask = Ask(this, R.string.other_title, getString(R.string.other_text, LEAST_KB, MOST_KB), R.string.use) {}
        val field = ask.input(R.string.other_hint, InputType.TYPE_CLASS_NUMBER)
        fun size() = field.text.toString().toIntOrNull()?.takeIf { it in LEAST_KB..MOST_KB }
        fun check() = ask.yes.run {
            isEnabled = size() != null
            alpha = if (isEnabled) 1f else 0.4f
        }
        field.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) = check()
            override fun afterTextChanged(text: Editable?) = Unit
        })
        check()
        ask.yes.setOnClickListener {
            ask.dismiss()
            size()?.let { choose(it * 1000L) }
        }
        ask.show()
    }

    // Save and share

    private fun askFolder() = Ask(this, R.string.folder_title, getString(R.string.folder_text), R.string.folder_choose) {
        startActivityForResult(chooseFolder, 0)
    }.show()

    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        val chosen = data?.data ?: return
        contentResolver.takePersistableUriPermission(chosen, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        folder = chosen
        if (finished) save()
    }

    private fun save() {
        saving = true
        refresh()
        val list = Recents(this)
        val photos = ready.filter { it.saved == null }
        disk.execute {
            var failed = false
            for (item in photos) {
                val small = item.small!!
                val uri = try {
                    savePhoto(small, item.name)
                } catch (e: Exception) { // No space, or the folder is gone.
                    failed = true
                    break
                }
                try {
                    ParcelFileDescriptor.open(small, ParcelFileDescriptor.MODE_READ_ONLY).use {
                        val key = fingerprint(it)
                        list.add(key, nameOf(uri), uri, 1, false, it, ours = true)
                        list.setPreview(key, item.picture)
                    }
                } catch (e: Exception) { // The photo is safe. Only the list does not have it.
                }
                runOnUiThread { item.saved = uri }
            }
            runOnUiThread {
                saving = false
                if (failed) {
                    tell(getString(R.string.cannot_save))
                    folder = null // It may be gone, so ask again.
                }
                if (!isDestroyed) refresh()
            }
        }
    }

    private fun share() {
        if (!share(ready.mapNotNull { it.saved }, "image/jpeg")) tell(getString(R.string.cannot_share))
    }
}
