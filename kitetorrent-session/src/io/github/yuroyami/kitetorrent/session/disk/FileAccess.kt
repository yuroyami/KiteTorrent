// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.disk

import kotlinx.io.IOException

/**
 * An open file that can be read and written at any offset. This is the one thing a torrent client
 * needs from the filesystem that kotlinx-io, whose files are streams, does not have. Only one
 * caller at a time may use it, because some platforms have to seek first. Only [flush] can run beside others.
 */
internal interface FileAccess {
    /** Read up to [length] bytes at [offset] into [into]. The result is how many there were, 0 at the end. */
    fun readAt(offset: Long, into: ByteArray, intoOffset: Int, length: Int): Int

    /** Write [length] bytes of [from] at [offset]. The file grows if it has to. */
    fun writeAt(offset: Long, from: ByteArray, fromOffset: Int, length: Int)

    fun length(): Long

    /**
     * Make the file [size] bytes long, with the space for them really reserved. If there is not
     * enough of it this throws. What the file already has stays as it is.
     */
    fun reserve(size: Long)

    /** Cut the file to [size] bytes. */
    fun truncate(size: Long)

    /** Return once everything written is on the device. */
    fun flush()

    fun close()
}

/** Open the file at [path]. It is created if it is not there, unless [readOnly]. */
internal expect fun openFile(path: String, readOnly: Boolean): FileAccess

/** Whether [path] itself is a symbolic link, wherever it leads, and also if it leads nowhere. */
internal expect fun isLink(path: String): Boolean

/**
 * What changes when somebody replaces or edits the file at [path], without reading it: its size, the time
 * of the last change, and the number the system knows it by, or its real path where there is none. Null
 * if there is no file. A link leads to the file that it points to.
 */
internal expect fun fingerprintOf(path: String): String?

/**
 * Give the file [from] the name [to] in one step, and replace what is there. Not every platform
 * version has this in kotlinx-io. Fails between two devices.
 */
internal expect fun replaceFile(from: String, to: String)

/** Make the directory [path] and those above it. It is no error if somebody else makes them just now. */
internal expect fun createDirectories(path: String)

/** The plain way to reserve space, for where the system has no better one. */
internal fun FileAccess.fillWithZeros(size: Long) {
    val zeros = ByteArray(1 shl 20)
    var at = length()
    while (at < size) {
        val n = minOf(size - at, zeros.size.toLong()).toInt()
        writeAt(at, zeros, 0, n)
        at += n
    }
}

/** Fill [into] from [offset] on, or throw [MissingDataException] where the file ends. */
internal fun FileAccess.readFully(offset: Long, into: ByteArray, intoOffset: Int, length: Int, what: () -> String) {
    var done = 0
    while (done < length) {
        val n = readAt(offset + done, into, intoOffset + done, length - done)
        if (n <= 0) throw MissingDataException("${what()} ends too early")
        done += n
    }
}

internal class StorageClosedException : IllegalStateException("the storage is closed")

/** There is something already where a file was to go. Nothing was changed. */
public class StorageCollisionException(public val path: String) : IOException("there is something at $path already")
