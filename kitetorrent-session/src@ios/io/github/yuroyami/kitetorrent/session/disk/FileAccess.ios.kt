// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

@file:OptIn(ExperimentalForeignApi::class)

package io.github.yuroyami.kitetorrent.session.disk

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import kotlinx.io.IOException
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import platform.posix.EINTR
import platform.posix.ENOSPC
import platform.posix.F_ALLOCATEALL
import platform.posix.F_PEOFPOSMODE
import platform.posix.F_PREALLOCATE
import platform.posix.O_CREAT
import platform.posix.O_RDONLY
import platform.posix.O_RDWR
import platform.posix.SEEK_END
import platform.posix.S_IFMT
import platform.posix.S_IFREG
import platform.posix.errno
import platform.posix.fcntl
import platform.posix.fstore_t
import platform.posix.fsync
import platform.posix.ftruncate
import platform.posix.lseek
import platform.posix.mkdir
import platform.posix.pread
import platform.posix.pwrite
import platform.posix.readlink
import platform.posix.rename
import platform.posix.stat
import platform.posix.strerror

internal actual fun isLink(path: String): Boolean = memScoped {
    val target = allocArray<ByteVar>(1)
    readlink(path, target, 1.convert()) >= 0
}

internal actual fun fingerprintOf(path: String): String? = memScoped {
    val stat = alloc<stat>()
    if (stat(path, stat.ptr) != 0 || stat.st_mode.toInt() and S_IFMT.toInt() != S_IFREG.toInt()) return null
    "${stat.st_size} ${stat.st_mtimespec.tv_sec}.${stat.st_mtimespec.tv_nsec} ${stat.st_ino}"
}

internal actual fun replaceFile(from: String, to: String) {
    if (rename(from, to) != 0) throw IOException("cannot rename $from to $to: ${strerror(errno)?.toKString()}")
}

internal actual fun createDirectories(path: String) {
    if (isDirectory(path)) return
    parentOf(path)?.let(::createDirectories)
    if (mkdir(path, 0x1FF.convert() /* 0777, less the umask */) != 0 && !isDirectory(path)) {
        throw IOException("cannot create the directory $path: ${strerror(errno)?.toKString()}")
    }
}

private fun isDirectory(path: String) = SystemFileSystem.metadataOrNull(Path(path))?.isDirectory == true

internal actual fun openFile(path: String, readOnly: Boolean): FileAccess = object : FileAccess {
    /** -1 once it is closed, because the system gives the number to the next file that is opened. */
    private var fd = platform.posix.open(path, if (readOnly) O_RDONLY else O_RDWR or O_CREAT, 0x1A4 /* 0644 */)

    init {
        if (fd < 0) fail("open")
    }

    override fun readAt(offset: Long, into: ByteArray, intoOffset: Int, length: Int): Int {
        if (length == 0) return 0
        return into.usePinned {
            var n: Long
            do n = pread(fd, it.addressOf(intoOffset), length.convert(), offset).toLong() while (n < 0 && errno == EINTR)
            if (n < 0) fail("read")
            n.toInt()
        }
    }

    override fun writeAt(offset: Long, from: ByteArray, fromOffset: Int, length: Int) {
        if (length == 0) return
        from.usePinned { pinned ->
            var done = 0
            while (done < length) {
                val n = pwrite(fd, pinned.addressOf(fromOffset + done), (length - done).convert(), offset + done)
                if (n < 0 && errno == EINTR) continue
                if (n <= 0) fail("write")
                done += n.toInt()
            }
        }
    }

    override fun length(): Long = lseek(fd, 0, SEEK_END).also { if (it < 0) fail("seek") }

    override fun reserve(size: Long) {
        val more = size - length()
        if (more <= 0) return
        val reserved = memScoped {
            val request = alloc<fstore_t>()
            request.fst_flags = F_ALLOCATEALL.convert()
            request.fst_posmode = F_PEOFPOSMODE
            request.fst_offset = 0
            request.fst_length = more
            fcntl(fd, F_PREALLOCATE, request.ptr) != -1
        }
        if (!reserved && errno == ENOSPC) fail("reserve space for")
        if (!reserved) return fillWithZeros(size) // not every filesystem can do it
        truncate(size)
    }

    override fun truncate(size: Long) {
        if (ftruncate(fd, size) != 0) fail("resize")
    }

    override fun flush() {
        if (fsync(fd) != 0) fail("sync")
    }

    override fun close() {
        val open = fd
        fd = -1
        // Not a second time if this fails: the number is free all the same.
        if (open >= 0 && platform.posix.close(open) != 0) fail("close")
    }

    private fun fail(what: String): Nothing = throw IOException("cannot $what $path: ${strerror(errno)?.toKString()}")
}
