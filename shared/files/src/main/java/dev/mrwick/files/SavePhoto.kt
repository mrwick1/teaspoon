package dev.mrwick.files

import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment.DIRECTORY_PICTURES
import android.provider.DocumentsContract
import android.provider.MediaStore
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** The app of Android that has the files of the phone and the memory card. */
private const val STORAGE = "com.android.externalstorage.documents"

/** Before Android 10, an app needs a permission for the whole storage to use the Pictures folder. A folder that you choose needs none. */
val needsFolder = Build.VERSION.SDK_INT < 29

/** The folder that you chose, on phones before Android 10. */
var Activity.folder: Uri?
    get() = getSharedPreferences("settings", Context.MODE_PRIVATE).getString("folder", null)?.let(Uri::parse)
    set(value) = getSharedPreferences("settings", Context.MODE_PRIVATE).edit().putString("folder", value?.toString()).apply()

/** Where the new photos are, such as Pictures/Teaspoon. Null if only the app of the folder knows its name. */
val Activity.savedIn: String?
    get() {
        if (!needsFolder) return "$DIRECTORY_PICTURES/Teaspoon"
        val chosen = folder?.takeIf { it.authority == STORAGE } ?: return null
        return DocumentsContract.getTreeDocumentId(chosen).substringAfter(':').ifEmpty { null } // Such as primary:Pictures/Small.
    }

/** Opens the folder Pictures, so that you only have to agree. Without this, the first thing that you see is an empty list. */
val chooseFolder: Intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).putExtra(
    DocumentsContract.EXTRA_INITIAL_URI,
    DocumentsContract.buildDocumentUri(STORAGE, "primary:$DIRECTORY_PICTURES"),
)

/** Keeps the folder from the answer to [chooseFolder] for all later photos. Returns false if you chose none. */
fun Activity.keepFolder(data: Intent?): Boolean {
    val chosen = data?.data ?: return false
    contentResolver.takePersistableUriPermission(chosen, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
    folder = chosen
    return true
}

/**
 * Saves a copy of [photo] as [name] where the gallery finds it. Android changes the name if it is taken.
 * Throws if it did not work, and then there is no new file. Slow.
 */
fun Activity.savePhoto(photo: File, name: String): Uri = try {
    saveAs(photo, name)
} catch (e: Exception) { // Android adds a number to a name that is taken, but it stops after about 30. The time makes a new name.
    saveAs(photo, name.removeSuffix(".jpg") + SimpleDateFormat(" yyyy-MM-dd HH.mm.ss.SSS", Locale.US).format(Date()) + ".jpg")
}

private fun Activity.saveAs(photo: File, name: String): Uri {
    val to = (if (needsFolder) newInFolder(name) else newInPictures(name)) ?: throw IOException()
    try {
        contentResolver.openOutputStream(to)!!.use { out -> photo.inputStream().use { it.copyTo(out) } }
        if (!needsFolder) contentResolver.update(to, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        return to
    } catch (e: Exception) { // Half a photo is worse than none.
        if (needsFolder) delete(to) else contentResolver.delete(to, null, null)
        throw e
    }
}

private fun Activity.newInPictures(name: String) = contentResolver.insert(
    MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
    ContentValues().apply {
        put(MediaStore.MediaColumns.DISPLAY_NAME, name)
        put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
        put(MediaStore.MediaColumns.RELATIVE_PATH, "$DIRECTORY_PICTURES/Teaspoon")
        put(MediaStore.MediaColumns.IS_PENDING, 1) // Hides it until it is complete.
    },
)

private fun Activity.newInFolder(name: String): Uri? {
    val folder = folder!!
    val parent = DocumentsContract.buildDocumentUriUsingTree(folder, DocumentsContract.getTreeDocumentId(folder))
    return DocumentsContract.createDocument(contentResolver, parent, "image/jpeg", name)
}

/** Shows [photo] in the photo app of the phone. Returns false if there is none, or the photo is gone. */
fun Activity.viewPhoto(photo: Uri) = try {
    startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(photo, "image/jpeg").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    true
} catch (e: RuntimeException) {
    false
}
