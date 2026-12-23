package dev.mrwick.pdf

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import dev.mrwick.pdfium.Recents
import java.io.File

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
