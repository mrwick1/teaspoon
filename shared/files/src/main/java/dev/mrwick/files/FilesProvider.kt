package dev.mrwick.files

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.io.File

/** The camera app writes here. */
val Context.cameraPhoto get() = File(filesDir, "camera.jpg")

/** Opens the camera app of the phone, so this app needs no camera permission. Returns false if there is none. */
fun Activity.takePhoto(request: Int): Boolean {
    cameraPhoto.delete()
    val to = address("camera.jpg")
    val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).putExtra(MediaStore.EXTRA_OUTPUT, to)
        .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
    intent.clipData = ClipData.newRawUri(null, to)
    return try {
        startActivityForResult(intent, request)
        true
    } catch (e: ActivityNotFoundException) {
        false
    }
}

/** The type of a Word file. */
const val DOCX = "application/vnd.openxmlformats-officedocument.wordprocessingml.document"

/** The type of a text file. */
const val TEXT = "text/plain"

/** The address of a file in the folder "share" of the cache, for the app that you share it with. */
fun Context.sharedFile(name: String) = address("share/${Uri.encode(name)}")

private fun Context.address(path: String): Uri = Uri.parse("content://$packageName.files/$path")

/** Lets the camera app write one photo, and the app that you share with read one file. The app puts it in its manifest, with the authority "<id of the app>.files". */
class FilesProvider : ContentProvider() {
    private fun camera(uri: Uri) = uri.path == "/camera.jpg"
    private fun shared(uri: Uri) = File(File(context!!.cacheDir, "share"), File(uri.lastPathSegment!!).name)

    override fun onCreate() = true
    override fun getType(uri: Uri) = if (camera(uri)) "image/jpeg" else if (shared(uri).name.endsWith(".docx")) DOCX
        else if (shared(uri).name.lowercase().let { it.endsWith(".txt") || it.endsWith(".md") || it.endsWith(".log") }) TEXT else "application/pdf"

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        if (camera(uri)) ParcelFileDescriptor.open(context!!.cameraPhoto, ParcelFileDescriptor.parseMode(mode))
        else ParcelFileDescriptor.open(shared(uri), ParcelFileDescriptor.MODE_READ_ONLY)

    override fun query(uri: Uri, columns: Array<String>?, where: String?, values: Array<String>?, order: String?): Cursor {
        val names = columns ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        val cursor = MatrixCursor(names)
        if (!camera(uri)) cursor.addRow(names.map {
            when (it) {
                OpenableColumns.DISPLAY_NAME -> shared(uri).name
                OpenableColumns.SIZE -> shared(uri).length()
                else -> null
            }
        })
        return cursor
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, where: String?, args: Array<String>?) = 0
    override fun delete(uri: Uri, where: String?, args: Array<String>?) = 0
}
