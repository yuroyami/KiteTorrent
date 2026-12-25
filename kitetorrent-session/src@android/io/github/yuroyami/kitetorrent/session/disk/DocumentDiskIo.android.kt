// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.disk

import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import io.github.yuroyami.kitetorrent.session.blockingCalls
import io.github.yuroyami.kitetorrent.torrent.FileStorage
import kotlinx.coroutines.CoroutineDispatcher
import java.io.EOFException
import java.io.IOException

/**
 * A torrent in files that have no path, such as the documents in a folder that the user has picked. The
 * app opens them, because only the app has the permission:
 *
 * ```kotlin
 * DocumentDiskIo(torrent.storage) { file, forWriting ->
 *     val document = documents[file] ?: if (forWriting) create(file) else null
 *     document?.let { contentResolver.openFileDescriptor(it, "rw") }
 * }
 * ```
 *
 * It does less than [FileDiskIo]. Torrents cannot be moved and files cannot be renamed: both throw an
 * [UnsupportedOperationException]. There is no part file, so the pieces that an unwanted file shares
 * with a wanted one are written into the unwanted one, which has to be made for that. The files must
 * allow writing at any place, which those of a cloud provider often do not.
 *
 * @param dispatcher where the blocking calls run, [open] too.
 * @param maxOpenFiles how many files may be open at once.
 * @param open opens the file with this index in [FileStorage.files], with the mode `rw`, or `r` if it is only
 *   to be seeded. With `forWriting` it makes the file if it is not there, and never empties one that is.
 *   Without, the result is null if there is none. The descriptor is closed for you. It is not called for pad files.
 */
public class DocumentDiskIo(
    storage: FileStorage,
    dispatcher: CoroutineDispatcher = blockingCalls,
    maxOpenFiles: Int = FileDiskIo.DEFAULT_MAX_OPEN_FILES,
    open: (file: Int, forWriting: Boolean) -> ParcelFileDescriptor?,
) : DiskIo by OpenedFilesDiskIo(
    storage, dispatcher, maxOpenFiles,
    open = { file, forWriting ->
        open(file, forWriting)?.let(::DescriptorAccess)
            ?: if (forWriting) throw IOException("${storage.files[file].path} was not opened") else null
    },
    fingerprint = { file ->
        open(file, false)?.use {
            val stat = Os.fstat(it.fileDescriptor)
            "${stat.st_size} ${stat.st_mtime} ${stat.st_ino}"
        }.orEmpty()
    },
)

private class DescriptorAccess(private val file: ParcelFileDescriptor) : FileAccess {
    private inline fun <T> io(block: () -> T): T = try {
        block()
    } catch (e: ErrnoException) {
        throw IOException("the file cannot be used at any place, or there is no space", e)
    }

    override fun readAt(offset: Long, into: ByteArray, intoOffset: Int, length: Int): Int =
        if (length == 0) 0 else io { Os.pread(file.fileDescriptor, into, intoOffset, length, offset) }

    override fun writeAt(offset: Long, from: ByteArray, fromOffset: Int, length: Int) = io {
        var done = 0
        while (done < length) {
            val n = Os.pwrite(file.fileDescriptor, from, fromOffset + done, length - done, offset + done)
            if (n <= 0) throw EOFException("wrote $done of $length bytes")
            done += n
        }
    }

    override fun length(): Long = io { Os.fstat(file.fileDescriptor).st_size }

    override fun reserve(size: Long) = io { Os.posix_fallocate(file.fileDescriptor, 0, size) }

    override fun truncate(size: Long) = io { Os.ftruncate(file.fileDescriptor, size) }

    override fun flush() = io { Os.fsync(file.fileDescriptor) }

    override fun close() = file.close()
}
