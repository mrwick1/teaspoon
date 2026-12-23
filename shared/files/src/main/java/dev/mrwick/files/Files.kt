package dev.mrwick.files

import android.app.Activity
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.os.ParcelFileDescriptor.AutoCloseInputStream
import android.os.ParcelFileDescriptor.MODE_READ_ONLY
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants.SEEK_SET
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/** For slow file work. In a PDF app, it must not run on the thread of PDFium, where it would stop the drawing. */
val disk: Executor = Executors.newCachedThreadPool()

/** PDFium jumps around in the file. Some apps send a one-way stream, so copy that to a file first. */
fun seekable(file: ParcelFileDescriptor, cache: File): ParcelFileDescriptor {
    try {
        Os.lseek(file.fileDescriptor, 0, SEEK_SET)
        return file
    } catch (e: ErrnoException) {
        val copy = File.createTempFile("open", ".pdf", cache)
        try {
            AutoCloseInputStream(file).use { from -> copy.outputStream().use { from.copyTo(it) } }
            return ParcelFileDescriptor.open(copy, MODE_READ_ONLY)
        } finally {
            copy.delete() // The open descriptor keeps the data until it closes.
        }
    }
}

/**
 * Names a document by its content. WhatsApp and other apps give the same file a new address each
 * time. The size, the start and the end are enough, and reading them is fast for any file size.
 */
fun fingerprint(file: ParcelFileDescriptor): String {
    val channel = FileInputStream(file.fileDescriptor).channel // Not closed: the caller owns the file.
    val size = channel.size()
    val hash = MessageDigest.getInstance("SHA-256")
    val block = ByteBuffer.allocate(64 * 1024)
    for (start in longArrayOf(0, maxOf(0, size - block.capacity()))) {
        block.clear()
        while (block.hasRemaining() && channel.read(block, start + block.position()) > 0) Unit
        block.flip()
        hash.update(block)
    }
    return size.toString() + "-" + hash.digest().take(8).joinToString("") { "%02x".format(it) }
}

/** The name that a person knows for [uri]. */
fun Activity.nameOf(uri: Uri): String {
    val name = try {
        contentResolver.query(uri, null, null, null, null)?.use {
            fun text(column: String) = it.getColumnIndex(column).let { i -> if (i < 0) null else it.getString(i) }
            // Older phones have no name for a PDF in their own file list, only its path.
            if (it.moveToFirst()) text(OpenableColumns.DISPLAY_NAME) ?: text("_data")?.substringAfterLast('/') else null
        }
    } catch (e: Exception) { // The app that owns the file can throw anything. A name is not worth a failed open.
        null
    }
    return name ?: uri.lastPathSegment ?: getString(applicationInfo.labelRes)
}
