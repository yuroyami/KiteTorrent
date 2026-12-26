// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.disk

import android.annotation.SuppressLint
import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

internal actual fun isLink(path: String): Boolean = try {
    OsConstants.S_ISLNK(Os.lstat(path).st_mode)
} catch (_: ErrnoException) {
    false // there is nothing
}

internal actual fun fingerprintOf(path: String): String? = try {
    val stat = Os.stat(path)
    if (OsConstants.S_ISREG(stat.st_mode)) stat.asFingerprint { "${File(path).lastModified()}" } else null
} catch (_: ErrnoException) {
    null
}

/** Versions before 8.1 tell only the second here, and [olderTime] may know more. */
@SuppressLint("NewApi") // lint does not see that [version] is the one of the device
internal inline fun StructStat.asFingerprint(version: Int = Build.VERSION.SDK_INT, olderTime: () -> String): String {
    val changed = if (version >= Build.VERSION_CODES.O_MR1) st_mtim.run { "$tv_sec.$tv_nsec" } else olderTime()
    return "$st_size $changed $st_ino"
}

/** kotlinx-io and java.nio can do this from Android 8 on only. */
internal actual fun replaceFile(from: String, to: String) = try {
    Os.rename(from, to)
} catch (e: ErrnoException) {
    throw IOException("cannot rename $from to $to", e)
}

internal actual fun createDirectories(path: String) {
    val directory = File(path)
    if (!directory.mkdirs() && !directory.isDirectory) throw IOException("cannot create the directory $path")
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
        } catch (e: ErrnoException) {
            if (e.errno == OsConstants.ENOSPC) throw IOException("there is no space for $path", e)
            fillWithZeros(size) // not every filesystem can do it
        }
    }

    override fun truncate(size: Long) = file.setLength(size)

    override fun flush() = file.fd.sync()

    override fun close() = file.close()
}
