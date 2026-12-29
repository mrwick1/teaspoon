package dev.mrwick.documents

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
import android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
import android.content.pm.PackageManager.PERMISSION_GRANTED
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.ParcelFileDescriptor.MODE_READ_ONLY
import android.os.Process
import dev.mrwick.files.Recents
import dev.mrwick.files.delete
import dev.mrwick.files.fingerprint
import dev.mrwick.files.nameOf
import java.io.File
import java.io.FileNotFoundException
import org.json.JSONObject

/** A document on the screen. [file] is our own copy of it, and it never changes. [key] is the content that the file of the person has now. */
class Open(val name: String, val uri: Uri, var key: String, val file: File, val doc: Doc, val body: Body, val draft: Draft?)

/** Changes that are not in the file yet. If the app or the phone stops, they are still here. */
class Draft(val folder: File) {
    private val info = JSONObject(File(folder, "info").readText())
    /** The content of the file that these changes belong to. */
    val key: String = info.getString("key")
    val uri: Uri = Uri.parse(info.getString("uri"))
    val base = File(folder, "base")
    val text = File(folder, "text")
}

/** Opens and saves documents, and keeps the safety copies. All of it is slow. */
class Store(private val activity: Activity) {
    private val drafts = File(activity.filesDir, "drafts")
    private val backups = File(activity.filesDir, "backups")

    // Drafts

    fun drafts(): List<Draft> = synchronized(lock) {
        drafts.listFiles().orEmpty().mapNotNull {
            try { Draft(it).takeIf { draft -> draft.base.exists() } } catch (e: Exception) { null } // It stopped while it made the draft.
        }
    }

    /** The changes for the document at [uri]. Some apps send the same file with a new address each time, so its content counts too. */
    fun draft(uri: Uri): Draft? {
        val all = drafts()
        if (all.isEmpty()) return null
        all.find { it.uri == uri }?.let { return it }
        val copy = File.createTempFile("key", null, activity.cacheDir)
        return try {
            read(uri, copy)
            val key = key(copy)
            all.find { it.key == key }.takeIf { copy.length() > 0 } // All empty files look the same.
        } catch (e: Exception) { // Then opening it will fail too, and says why.
            null
        } finally {
            copy.delete()
        }
    }

    /** Writes the changes in [pieces] next to a copy of the document. */
    fun keep(open: Open, pieces: List<Piece>) = synchronized(lock) {
        val folder = folder(drafts, open.uri)
        val info = File(folder, "info")
        if (!info.exists()) {
            folder.mkdirs()
            open.file.copyTo(File(folder, "base"), overwrite = true)
            whole(info) { it.writeText(JSONObject().put("key", open.key).put("uri", open.uri.toString()).toString()) }
        }
        whole(File(folder, "text")) { part -> part.outputStream().buffered().use { open.doc.draft(pieces, it) } }
    }

    fun drop(uri: Uri): Unit = synchronized(lock) { folder(drafts, uri).deleteRecursively() }

    // Older versions

    /** The version from before the last save. */
    fun backup(uri: Uri): File? = folder(backups, uri).takeIf(File::exists)

    /** The version from before the first save. Null if that is the same one. */
    fun original(uri: Uri): File? {
        val last = backup(uri) ?: return null
        return first(last).takeIf { it.exists() && key(it) != key(last) }
    }

    private fun first(last: File) = File(last.path + ".first")

    /** Makes the [old] version a draft. It is only in the file of the person after they press Save. */
    fun goBack(open: Open, old: File) = synchronized(lock) {
        val folder = folder(drafts, open.uri)
        folder.deleteRecursively()
        folder.mkdirs()
        old.copyTo(File(folder, "base"))
        whole(File(folder, "info")) { it.writeText(JSONObject().put("key", open.key).put("uri", open.uri.toString()).toString()) }
    }

    /** Forgets all that we keep for a document. The file of the person stays. */
    fun forget(uri: Uri) = synchronized(lock) {
        drop(uri)
        folder(backups, uri).let { it.delete(); first(it).delete() }
    }

    fun forgetAll() = synchronized(lock) {
        drafts.deleteRecursively()
        backups.deleteRecursively()
    }

    private fun folder(of: File, uri: Uri) = File(of, java.util.UUID.nameUUIDFromBytes(uri.toString().toByteArray()).toString())

    /** Writes a file so that it is there as a whole, or not at all. */
    private fun whole(to: File, write: (File) -> Unit) {
        to.parentFile!!.mkdirs()
        val part = File(to.path + ".part")
        write(part)
        if (!part.renameTo(to)) throw java.io.IOException()
    }

    // Open

    /** Opens the document at [uri]. With a [draft], it opens the changes that were not saved. */
    fun open(from: Uri, draft: Draft?, recents: Recents): Open {
        var uri = draft?.uri ?: from
        val name = recents.all().find { it.uri == uri }?.name ?: activity.nameOf(uri)
        val copy = File.createTempFile("open", null, activity.cacheDir)
        try {
            val key = try {
                read(uri, copy)
                key(copy)
            } catch (e: Exception) {
                if (draft == null) throw e // The file is gone, but the changes are not.
                ""
            }
            if (draft != null) draft.base.copyTo(copy, overwrite = true)
            val doc = Doc.open(copy, name)
            try {
                // After a change by another app, the key of the draft makes Save notice it.
                val body = doc.body(draft?.text?.takeIf(File::exists))
                val now = draft?.key ?: key
                remember(now, name, uri, copy, body.items.size, recents)
                // The list has a copy of a file that we can only read once. Tomorrow, that is the one to open.
                if (!canWrite(uri) && copy.length() > 0) recents.all().find { it.key == now }?.let { uri = it.uri }
                return Open(name, uri, now, copy, doc, body, draft)
            } catch (e: Throwable) {
                doc.close()
                throw e
            }
        } catch (e: Throwable) {
            copy.delete()
            throw e
        }
    }

    private fun read(uri: Uri, to: File) {
        val from = activity.contentResolver.openInputStream(uri) ?: throw FileNotFoundException()
        from.use { to.outputStream().use { out -> it.copyTo(out) } }
    }

    private fun key(file: File) = ParcelFileDescriptor.open(file, MODE_READ_ONLY).use(::fingerprint)

    /** Puts a document in the list of recent files. */
    private fun remember(key: String, name: String, uri: Uri, file: File, items: Int, recents: Recents) = try {
        val ours = hold(uri)
        ParcelFileDescriptor.open(file, MODE_READ_ONLY).use { recents.add(key, name, uri, items, false, it, ours) }
    } catch (e: Exception) { // No space. The document is open, so carry on.
    }

    /** Asks Android to let us read and write the file also tomorrow. Returns false if only a copy will do. */
    private fun hold(uri: Uri): Boolean {
        if (uri.scheme != "content") return true // Our own copy.
        for (flags in intArrayOf(FLAG_GRANT_READ_URI_PERMISSION or FLAG_GRANT_WRITE_URI_PERMISSION, FLAG_GRANT_READ_URI_PERMISSION)) try {
            activity.contentResolver.takePersistableUriPermission(uri, flags)
            return true
        } catch (e: SecurityException) { // Only for now, or only to read.
        }
        // A file in the folder that you chose.
        return android.provider.DocumentsContract.isTreeUri(uri)
    }

    // Save

    enum class Saved { YES, NO, CHANGED }

    fun canWrite(uri: Uri) = uri.scheme == "content" &&
        activity.checkUriPermission(uri, Process.myPid(), Process.myUid(), FLAG_GRANT_WRITE_URI_PERMISSION) == PERMISSION_GRANTED

    /**
     * Writes the document over its own file. The version from before your changes goes to [backups]
     * first, and the very first one stays there. If something goes wrong halfway, that version goes back in the file.
     */
    fun save(open: Open, pieces: List<Piece>, recents: Recents): Saved {
        val new = File.createTempFile("save", null, activity.cacheDir)
        val old = File.createTempFile("old", null, activity.cacheDir)
        try {
            open.doc.write(pieces, new)
            try {
                read(open.uri, old)
            } catch (e: FileNotFoundException) {
                return Saved.CHANGED
            }
            if (key(old) != open.key) return Saved.CHANGED // Another app wrote in it since you opened it.
            synchronized(lock) {
                val last = folder(backups, open.uri)
                // Version 0.1 kept only the last one. Then that is the oldest that we have.
                if (!first(last).exists()) whole(first(last)) { (if (last.exists()) last else old).copyTo(it, overwrite = true) }
                whole(last) { old.copyTo(it, overwrite = true) }
                // Both versions of the 20 documents that you saved last.
                backups.listFiles()!!.groupBy { it.name.substringBefore('.') }.values.sortedByDescending { it.maxOf(File::lastModified) }.drop(20).flatten().forEach(File::delete)
            }
            val key = key(new)
            if (!write(new, open.uri, key)) {
                write(old, open.uri, open.key)
                return Saved.NO
            }
            recents.saved(open.key, key, new.length())
            open.key = key
            drop(open.uri)
            return Saved.YES
        } catch (e: Exception) { // No space, or the app of the file went away. The draft still has your changes.
            return Saved.NO
        } finally {
            new.delete()
            old.delete()
        }
    }

    /** Writes the document to a new file that the file picker made. */
    fun saveCopy(open: Open, pieces: List<Piece>, to: Uri): Boolean {
        val new = File.createTempFile("save", null, activity.cacheDir)
        return try {
            open.doc.write(pieces, new)
            (write(new, to, key(new))).also { if (it) { hold(to); drop(open.uri) } }
        } catch (e: Exception) {
            false
        } finally {
            new.delete()
        }
    }

    /** Writes an empty document to the new file at [uri] that the file picker made. If that fails, the new file is deleted. */
    fun create(uri: Uri, word: Boolean): Boolean {
        val new = File.createTempFile("new", null, activity.cacheDir)
        val worked = try {
            if (word) new.outputStream().use(::writeBlank)
            write(new, uri, key(new))
        } catch (e: Exception) {
            false
        } finally {
            new.delete()
        }
        if (!worked) activity.delete(uri)
        return worked
    }

    /** Writes, and then reads it back. Some places say that all is well and keep only half. */
    private fun write(from: File, to: Uri, key: String): Boolean = try {
        (activity.contentResolver.openOutputStream(to, "wt") ?: throw FileNotFoundException()).use { out -> from.inputStream().use { it.copyTo(out) } }
        val check = File.createTempFile("check", null, activity.cacheDir)
        try {
            read(to, check)
            key(check) == key
        } finally {
            check.delete()
        }
    } catch (e: Exception) {
        false
    }

    /** Makes the file for the share screen, with all changes. */
    fun share(open: Open, pieces: List<Piece>): String {
        val folder = File(activity.cacheDir, "share")
        folder.deleteRecursively()
        folder.mkdirs()
        val clean = open.name.replace('/', '-')
        // The type of a shared file comes from its name, so a text file needs an ending that says text.
        val name = if (open.doc.plain) clean.let { if (TextFile.isText(it)) it else "$it.txt" } else clean.let { if (it.endsWith(".docx", true)) it.dropLast(5) else it } + ".docx"
        open.doc.write(pieces, File(folder, name))
        return name
    }

    private companion object {
        val lock = Any()
    }
}

/** Opens a document on its own screen, so Back returns to the list. */
fun Context.documentScreen(uri: Uri): Intent =
    Intent(this, MainActivity::class.java).setData(uri).addFlags(FLAG_GRANT_READ_URI_PERMISSION or FLAG_GRANT_WRITE_URI_PERMISSION)
