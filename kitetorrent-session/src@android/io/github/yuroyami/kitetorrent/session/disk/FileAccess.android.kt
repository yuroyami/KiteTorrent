package io.github.yuroyami.kitetorrent.session.disk

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.RandomAccessFile

internal actual fun isLink(path: String): Boolean = try {
    OsConstants.S_ISLNK(Os.lstat(path).st_mode)
} catch (_: ErrnoException) {
    false // there is nothing
}

internal actual fun openFile(path: String, readOnly: Boolean): FileAccess = object : FileAccess {
    private val file = RandomAccessFile(path, if (readOnly) "r" else "rw")

    override fun readAt(offset: Long, into: ByteArray, intoOffset: Int, length: Int): Int {
        file.seek(offset)
        return file.read(into, intoOffset, length).coerceAtLeast(0)
    }

    override fun writeAt(offset: Long, from: ByteArray, fromOffset: Int, length: Int) {
        file.seek(offset)
        file.write(from, fromOffset, length)
    }

    override fun length(): Long = file.length()

    override fun reserve(size: Long) {
        try {
            Os.posix_fallocate(file.fd, 0, size)
        } catch (_: ErrnoException) {
            fillWithZeros(size) // not every filesystem can do it, and a full one fails here too
        }
    }

    override fun flush() = file.fd.sync()

    override fun close() = file.close()
}
