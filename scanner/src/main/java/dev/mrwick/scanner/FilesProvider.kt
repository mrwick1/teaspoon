package dev.mrwick.scanner

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File

/** Lets the camera app write one photo, and the app that you share with read one PDF. */
class FilesProvider : ContentProvider() {
    private fun camera(uri: Uri) = uri == CAMERA
    private fun shared(uri: Uri) = File(File(context!!.cacheDir, "share"), File(uri.lastPathSegment!!).name)

    override fun onCreate() = true
    override fun getType(uri: Uri) = if (camera(uri)) "image/jpeg" else "application/pdf"

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
        if (camera(uri)) ParcelFileDescriptor.open(File(context!!.filesDir, "scan/camera.jpg"), ParcelFileDescriptor.parseMode(mode))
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

    companion object {
        val CAMERA: Uri = Uri.parse("content://com.teaspoonapps.scanner.files/camera.jpg")
        fun shared(name: String): Uri = Uri.parse("content://com.teaspoonapps.scanner.files/share/${Uri.encode(name)}")
    }
}
