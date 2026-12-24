package dev.mrwick.files

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.text.format.Formatter
import java.io.File
import java.io.FileInputStream
import org.json.JSONArray
import org.json.JSONObject

/** A document in the list. [key] is its fingerprint. [locked] means that it needs a password. [size] is 0 if we do not know it. */
class Recent(val key: String, val name: String, val uri: Uri, val pages: Int, val locked: Boolean, val size: Long) {
    /** Adds the size to [text], such as "3 pages · 2.4 MB". */
    fun withSize(context: Context, text: String) = if (size > 0) "$text · ${Formatter.formatShortFileSize(context, size)}" else text
}

/**
 * The documents that you opened last, and the place where you stopped in each one.
 *
 * A file from the file picker stays readable, so only its address is saved. A file from another app,
 * such as WhatsApp, is readable only once, so the list keeps a private copy in the cache.
 */
class Recents(private val context: Context, private val copyLimit: Long = 50_000_000) {
    private val list = context.getSharedPreferences("recents", Context.MODE_PRIVATE)
    private val positions = context.getSharedPreferences("positions", Context.MODE_PRIVATE)
    private val copies = File(context.cacheDir, "recent")

    fun position(key: String) = positions.getFloat(key, 0f)

    /** The page that you read last. It fills most of the screen, but [position] can start on the page above. */
    fun page(key: String) = positions.getInt("$key.page", position(key).toInt())

    fun setPosition(key: String, position: Float, page: Int) =
        positions.edit().putFloat(key, position).putInt("$key.page", page).apply()

    /** The file with a small picture of the page where you stopped. It can be missing. */
    fun preview(key: String) = File(copies, "$key.jpg")

    /** Saves the picture for a document in the list, or deletes the old one if [picture] is null. */
    fun setPreview(key: String, picture: Bitmap?) = synchronized(lock) {
        if (picture == null) preview(key).delete()
        else if (all().any { it.key == key }) {
            copies.mkdirs()
            preview(key).outputStream().use { picture.compress(Bitmap.CompressFormat.JPEG, 85, it) }
        }
    }

    fun all(): List<Recent> = synchronized(lock) {
        val saved = JSONArray(list.getString("list", "[]"))
        (0 until saved.length()).map { saved.getJSONObject(it) }
            .map {
                Recent(
                    it.getString("key"), it.getString("name"), Uri.parse(it.getString("uri")), it.getInt("pages"),
                    it.optBoolean("locked"), it.optLong("size"), // Old lists do not have them.
                )
            }
            .filter { it.copy?.exists() != false } // Android can empty the cache.
    }

    /** Puts a document at the top. [file] stays open. Slow if it needs a copy. If this app made the file at [uri], it is [ours], and we can always read it. */
    fun add(key: String, name: String, uri: Uri, pages: Int, locked: Boolean, file: ParcelFileDescriptor, ours: Boolean = false) = synchronized(lock) {
        val old = all()
        val same = old.find { it.key == key }
        val item = if (ours) Recent(key, name, uri, pages, locked, file.statSize)
        else Recent(key, same?.name ?: name, same?.uri ?: lasting(key, uri, file) ?: return, pages, locked, file.statSize)
        var space = copyLimit
        val (keep, drop) = (listOf(item) + old.filter { it.key != key }).withIndex().partition { (i, it) ->
            space -= it.copy?.length() ?: 0
            i < 20 && space >= 0
        }
        drop.forEach { forget(it.value) }
        save(keep.map { it.value })
    }

    /** You saved a document over itself, so its content has another [key] now. It keeps its place in the list, its picture and your place in it. */
    fun saved(old: String, key: String, size: Long) = synchronized(lock) {
        save(all().map { if (it.key == old) Recent(key, it.name, it.uri, it.pages, it.locked, size) else it })
        preview(old).renameTo(preview(key))
        positions.edit().putFloat(key, position(old)).putInt("$key.page", page(old)).remove(old).remove("$old.page").apply()
    }

    /** Forgets one document and your place in it. Your own file stays. */
    fun remove(uri: Uri) = synchronized(lock) {
        val (drop, keep) = all().partition { it.uri == uri }
        drop.forEach { forget(it); positions.edit().remove(it.key).remove("${it.key}.page").apply() }
        save(keep)
    }

    fun clear() = synchronized(lock) {
        all().forEach(::forget)
        copies.deleteRecursively()
        save(emptyList())
        positions.edit().clear().apply()
    }

    /** An address that still works tomorrow, or null if the file is too big to copy. */
    private fun lasting(key: String, uri: Uri, file: ParcelFileDescriptor): Uri? {
        try {
            context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            return uri
        } catch (e: SecurityException) { // The other app gave access for now only.
            val from = FileInputStream(file.fileDescriptor).channel // Not closed: the caller owns the file.
            if (from.size() > copyLimit) return null
            copies.mkdirs()
            val copy = File(copies, "$key.pdf")
            val part = File(copies, "$key.part") // A copy that stops halfway must not look complete.
            part.outputStream().channel.use { to ->
                var done = 0L
                while (done < from.size()) done += from.transferTo(done, from.size() - done, to).also { check(it > 0) }
            }
            part.renameTo(copy)
            return Uri.fromFile(copy)
        }
    }

    private fun forget(item: Recent) {
        preview(item.key).delete()
        val copy = item.copy
        if (copy != null) copy.delete()
        else try {
            context.contentResolver.releasePersistableUriPermission(item.uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: SecurityException) { // The file or its app is gone, and the permission with it.
        }
    }

    private fun save(items: List<Recent>) {
        val saved = JSONArray()
        for (it in items) {
            saved.put(
                JSONObject().put("key", it.key).put("name", it.name).put("uri", it.uri.toString()).put("pages", it.pages)
                    .put("locked", it.locked).put("size", it.size)
            )
        }
        list.edit().putString("list", saved.toString()).apply()
    }

    private val Recent.copy get() = if (uri.scheme == "file") File(uri.path!!) else null

    private companion object {
        val lock = Any()
    }
}
