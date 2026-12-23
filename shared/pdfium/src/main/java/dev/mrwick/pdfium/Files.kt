package dev.mrwick.pdfium

import android.os.ParcelFileDescriptor
import android.os.ParcelFileDescriptor.AutoCloseInputStream
import android.os.ParcelFileDescriptor.MODE_READ_ONLY
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants.SEEK_SET
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/** For slow file work. It must not run on [Pdfium.thread], where it would stop the drawing. */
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
