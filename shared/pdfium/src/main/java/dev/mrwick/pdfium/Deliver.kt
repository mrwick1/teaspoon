package dev.mrwick.pdfium

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.ParcelFileDescriptor.MODE_READ_ONLY
import android.provider.DocumentsContract
import java.io.File

/** The files in the answer of Android's file picker, or in what another app sends. */
fun Intent.chosen(): List<Uri> {
    val several = clipData?.let { clip -> List(clip.itemCount) { clip.getItemAt(it).uri } }.orEmpty().filterNotNull()
    return several.ifEmpty { listOfNotNull(data) }
}

/** The file picker gives the files in a random order. By name is what you see in most lists, and it puts photos in the order that you took them. */
fun Activity.byName(uris: List<Uri>, done: (List<Uri>) -> Unit) = disk.execute {
    val sorted = uris.map { nameOf(it) to it }.sortedBy { sortKey(it.first) }.map { it.second }
    runOnUiThread { if (!isDestroyed) done(sorted) }
}

/** Puts "Page 2" before "Page 10". */
fun sortKey(name: String) = name.lowercase().replace(Regex("[0-9]+")) { it.value.padStart(20, '0') }

/**
 * Copies the finished PDF [part] to the place [to] that you chose, and puts it in the list [saved].
 * [picture] is null for a PDF that must not be readable in the list. Returns false if it did not work,
 * and then there is no file at [to]. Slow.
 */
fun Activity.deliver(part: File, to: Uri, pages: Int, saved: Recents, picture: Bitmap?): Boolean {
    try {
        contentResolver.openOutputStream(to, "wt")!!.use { out -> part.inputStream().use { it.copyTo(out) } }
    } catch (e: Exception) { // No space, or the app that owns the place failed.
        delete(to) // Half a PDF is worse than none.
        return false
    }
    try {
        ParcelFileDescriptor.open(part, MODE_READ_ONLY).use {
            val key = fingerprint(it)
            if (saved.all().any { old -> old.uri == to }) saved.remove(to) // You replaced it.
            saved.add(key, nameOf(to), to, pages, false, it)
            saved.setPreview(key, picture)
        }
    } catch (e: Exception) { // The PDF is safe. Only the list does not have it.
    }
    return true
}

/** Deletes a file that the file picker made. */
fun Context.delete(uri: Uri) = try {
    DocumentsContract.deleteDocument(contentResolver, uri)
} catch (e: Exception) { // Its app cannot delete, or it is gone already.
    false
}

/** Opens Android's share screen for a PDF. Returns false if no app takes a PDF, or the file is gone. */
fun Activity.sharePdf(uri: Uri): Boolean {
    val send = Intent(Intent.ACTION_SEND).setType("application/pdf").putExtra(Intent.EXTRA_STREAM, uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    send.clipData = ClipData.newRawUri(null, uri) // Lets the share screen itself read the name.
    return try {
        // This app can take PDFs too, but you just came from it.
        startActivity(Intent.createChooser(send, null).putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(componentName)))
        true
    } catch (e: RuntimeException) {
        false
    }
}
