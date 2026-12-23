package dev.mrwick.pdf

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileInputStream
import org.json.JSONArray
import org.json.JSONObject

/** A document in the list. [key] is its fingerprint. */
class Recent(val key: String, val name: String, val uri: Uri, val pages: Int)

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

    fun setPosition(key: String, position: Float) = positions.edit().putFloat(key, position).apply()

    fun all(): List<Recent> = synchronized(lock) {
        val saved = JSONArray(list.getString("list", "[]"))
        (0 until saved.length()).map { saved.getJSONObject(it) }
            .map { Recent(it.getString("key"), it.getString("name"), Uri.parse(it.getString("uri")), it.getInt("pages")) }
            .filter { it.copy?.exists() != false } // Android can empty the cache.
    }

    /** Puts a document at the top. [file] stays open. Slow if it needs a copy. */
    fun add(key: String, name: String, uri: Uri, pages: Int, file: ParcelFileDescriptor) = synchronized(lock) {
        val old = all()
        val item = old.find { it.key == key } ?: Recent(key, name, lasting(key, uri, file) ?: return, pages)
        var space = copyLimit
        val (keep, drop) = (listOf(item) + old.filter { it.key != key }).withIndex().partition { (i, it) ->
            space -= it.copy?.length() ?: 0
            i < 20 && space >= 0
        }
        drop.forEach { forget(it.value) }
        save(keep.map { it.value })
    }

    /** Forgets one document and your place in it. Your own file stays. */
    fun remove(uri: Uri) = synchronized(lock) {
        val (drop, keep) = all().partition { it.uri == uri }
        drop.forEach { forget(it); positions.edit().remove(it.key).apply() }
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
            saved.put(JSONObject().put("key", it.key).put("name", it.name).put("uri", it.uri.toString()).put("pages", it.pages))
        }
        list.edit().putString("list", saved.toString()).apply()
    }

    private val Recent.copy get() = if (uri.scheme == "file") File(uri.path!!) else null

    private companion object {
        val lock = Any()
    }
}

/** Lets another app read a copy from [Recents] after you share it. */
class CopyProvider : ContentProvider() {
    // The address is the key and then the name, because some apps show the end of the address as the name.
    private fun find(uri: Uri) = Recents(context!!).all().find { it.key == uri.pathSegments.firstOrNull() && it.uri.scheme == "file" }

    override fun onCreate() = true
    override fun getType(uri: Uri) = "application/pdf"

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? =
        find(uri)?.let { ParcelFileDescriptor.open(File(it.uri.path!!), ParcelFileDescriptor.MODE_READ_ONLY) }

    override fun query(uri: Uri, columns: Array<String>?, where: String?, values: Array<String>?, order: String?): Cursor {
        val names = columns ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cursor = MatrixCursor(names)
        find(uri)?.let { item ->
            cursor.addRow(names.map {
                when (it) {
                    OpenableColumns.DISPLAY_NAME -> item.name
                    OpenableColumns.SIZE -> File(item.uri.path!!).length()
                    else -> null
                }
            })
        }
        return cursor
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, where: String?, args: Array<String>?) = 0
    override fun delete(uri: Uri, where: String?, args: Array<String>?) = 0
}
