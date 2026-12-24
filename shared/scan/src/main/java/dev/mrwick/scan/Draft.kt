package dev.mrwick.scan

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.AtomicFile
import dev.mrwick.photos.Photo
import dev.mrwick.photos.WHOLE
import dev.mrwick.photos.blackAndWhite
import dev.mrwick.ui.GridDrag
import java.io.File
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import org.json.JSONArray
import org.json.JSONObject

/**
 * One page of a scan. [corners] are the corners of the paper in the photo, from 0 to 1, as in [WHOLE].
 * [found] is true after the app looked for the corners, or after you changed the page.
 */
class ScanPage(val id: Int, val corners: FloatArray = WHOLE, val turns: Int = 0, val blackAndWhite: Boolean = false, val found: Boolean = false) {
    fun change(corners: FloatArray = this.corners, turns: Int = this.turns, blackAndWhite: Boolean = this.blackAndWhite) =
        ScanPage(id, corners, turns, blackAndWhite, found = true)

    /** The name of the finished page. Another cut gives another name, so an old picture never looks like the new one. */
    val made get() = "$id-${(corners.toList() + turns + blackAndWhite).hashCode().toUInt()}.jpg"
}

/**
 * The scan that is not a PDF yet. It is on the disk after each change, because a weak phone ends our app
 * while the camera is open. Change it on the main thread only.
 */
class Draft private constructor(private val folder: File) {
    private val list = AtomicFile(File(folder, "pages.json"))
    var pages = listOf<ScanPage>()
        private set

    /** The camera app writes here. */
    val camera = File(folder.parentFile, "camera.jpg") // The same as Context.cameraPhoto.

    init {
        folder.mkdirs()
        try {
            val saved = JSONArray(String(list.readFully()))
            pages = List(saved.length()) { saved.getJSONObject(it) }.map {
                val corners = it.getJSONArray("corners")
                ScanPage(it.getInt("id"), FloatArray(8) { i -> corners.getDouble(i).toFloat() }, it.getInt("turns"), it.getBoolean("blackAndWhite"), it.optBoolean("found", true)) // An old file has no "found", and its corners are the ones that you set.
            }.filter { photo(it.id).exists() }
        } catch (e: Exception) { // There is no draft.
        }
        val known = pages.map { it.id }
        files().filter { (idOf(it) ?: return@filter false) !in known }.forEach { it.delete() } // Android ended the app before it could.
    }

    private fun files() = folder.listFiles().orEmpty().asList()

    /** The page of a file, or null for the list and the camera. */
    private fun idOf(file: File) = file.name.substringBefore('.').substringBefore('-').toIntOrNull()

    fun photo(id: Int) = File(folder, "$id.photo")

    fun page(id: Int) = pages.find { it.id == id }

    /** Takes the photo in [from], and puts it in the place of page [instead] or at the end. Returns null if it is not a photo. */
    fun add(from: File, instead: Int? = null): ScanPage? {
        if (runCatching { Photo(from) }.isFailure) {
            from.delete()
            return null
        }
        var id = (System.currentTimeMillis() / 100 % Int.MAX_VALUE).toInt() // Never the number of a page that you deleted.
        while (photo(id).exists()) id++
        if (!from.renameTo(photo(id))) return null
        val old = instead?.let(::page)
        val new = ScanPage(id, blackAndWhite = (old ?: pages.lastOrNull())?.blackAndWhite ?: false)
        save(if (old == null) pages + new else pages.map { if (it === old) new else it })
        return new
    }

    private val searching = mutableMapOf<Int, MutableList<(Boolean) -> Unit>>()

    /**
     * Looks for the corners of page [id], if nobody did yet. [whole] is the whole photo if you have it, and then it stays yours.
     * Then calls [done] on the main thread, with true if the search put corners on the page. A change by you in the meantime wins.
     */
    fun search(id: Int, whole: Bitmap? = null, done: (Boolean) -> Unit = {}) {
        if (page(id)?.found != false) return
        searching[id]?.let { it += done; return }
        searching[id] = mutableListOf(done)
        worker.execute {
            val corners = runCatching {
                val own = whole ?: Photo(photo(id)).flat(WHOLE, 0, most = 1_200_000)
                try { findCorners(own) } finally { if (whole == null) own.recycle() }
            }.getOrNull() // A photo that we cannot read keeps the whole photo.
            Handler(Looper.getMainLooper()).post {
                val set = page(id)?.takeIf { !it.found }?.let { change(it.change(corners = corners ?: it.corners)); corners != null } ?: false
                searching.remove(id)?.forEach { it(set) }
            }
        }
    }

    fun change(page: ScanPage) = save(pages.map { if (it.id == page.id) page else it })

    /** Puts page [id] at place [to], counted after you take it out. */
    fun move(id: Int, to: Int) {
        val new = GridDrag.moved(pages.map { it.id }, setOf(id), to).mapNotNull(::page)
        if (new != pages) save(new)
    }

    fun delete(id: Int) = save(pages.filter { it.id != id })

    fun clear() = save(emptyList())

    private fun save(new: List<ScanPage>) {
        val out = list.startWrite()
        try {
            val json = JSONArray()
            for (it in new) {
                json.put(
                    JSONObject().put("id", it.id).put("corners", JSONArray(it.corners.map(Float::toDouble)))
                        .put("turns", it.turns).put("blackAndWhite", it.blackAndWhite).put("found", it.found)
                )
            }
            out.write(json.toString().toByteArray())
            list.finishWrite(out)
        } catch (e: java.io.IOException) { // No space. The pages stay in memory.
            list.failWrite(out)
        }
        val gone = pages.map { it.id } - new.map { it.id }.toSet()
        pages = new
        if (gone.isNotEmpty()) worker.execute { files().filter { idOf(it) in gone }.forEach { it.delete() } } // There, because it can be reading one now.
    }

    /** The finished page as a JPEG. Makes it if it is not there yet. Slow, so call it on [worker]. Throws if there is no space. */
    fun make(page: ScanPage): File {
        val made = File(folder, page.made)
        if (made.exists()) return made
        files().filter { it.name.startsWith("${page.id}-") }.forEach { it.delete() }
        val part = File(folder, "${page.id}-part")
        val picture = Photo(photo(page.id)).flat(page.corners, page.turns)
        if (page.blackAndWhite) blackAndWhite(picture)
        val written = part.outputStream().use { picture.compress(Bitmap.CompressFormat.JPEG, 85, it) }
        picture.recycle()
        check(written && part.renameTo(made))
        return made
    }

    // The PDFs for another screen, each in its own folder. The name of the folder starts with the pages that are in it.
    private val given = File(folder.parentFile, "scans")
    private val key get() = pages.map { it.made }.hashCode().toUInt().toString()

    /** A place for a PDF of all pages. The screen that gets it calls [delete] when it closes. */
    fun newFile(name: String): File {
        val now = System.currentTimeMillis()
        // Android can end the app before the screen closes. After a week nobody comes back to it.
        given.listFiles().orEmpty().filter { now - it.lastModified() > 7 * 24 * 3_600_000L }.forEach { it.deleteRecursively() }
        return File(given, "$key-$now/$name").also { it.parentFile!!.mkdirs() }
    }

    /** True if [uri] is a PDF from [newFile]. */
    fun made(uri: Uri) = folderOf(uri) != null

    /** True if [uri] has all pages of this scan, as they are now. */
    fun isIn(uri: Uri) = pages.isNotEmpty() && folderOf(uri)?.name?.substringBefore('-') == key

    /** Deletes a PDF from [newFile], and nothing else. */
    fun delete(uri: Uri) {
        folderOf(uri)?.deleteRecursively()
    }

    private fun folderOf(uri: Uri) = uri.takeIf { it.scheme == "file" }?.let { File(it.path!!).parentFile }?.takeIf { it.parentFile == given }

    companion object {
        /** One page at a time. Two big photos at once would fill the memory of a weak phone. */
        val worker: Executor = Executors.newSingleThreadExecutor()

        private var only: Draft? = null
        fun of(context: Context) = only ?: Draft(File(context.filesDir, "scan")).also { only = it }

        /** For a test: reads the disk again, as after Android ended the app. */
        fun forget() {
            only = null
        }
    }
}
