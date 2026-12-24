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
import platform.posix.F_ALLOCATEALL
import platform.posix.F_PEOFPOSMODE
import platform.posix.F_PREALLOCATE
import platform.posix.O_CREAT
import platform.posix.O_RDONLY
import platform.posix.O_RDWR
import platform.posix.SEEK_END
import platform.posix.errno
import platform.posix.fcntl
import platform.posix.fstore_t
import platform.posix.fsync
import platform.posix.ftruncate
import platform.posix.lseek
import platform.posix.pread
import platform.posix.pwrite
import platform.posix.readlink
import platform.posix.strerror

internal actual fun isLink(path: String): Boolean = memScoped {
    val target = allocArray<ByteVar>(1)
    readlink(path, target, 1.convert()) >= 0
}

internal actual fun openFile(path: String, readOnly: Boolean): FileAccess = object : FileAccess {
    private val fd = platform.posix.open(path, if (readOnly) O_RDONLY else O_RDWR or O_CREAT, 0x1A4 /* 0644 */)

    init {
        if (fd < 0) fail("open")
    }

    override fun readAt(offset: Long, into: ByteArray, intoOffset: Int, length: Int): Int {
        if (length == 0) return 0
        val n = into.usePinned { pread(fd, it.addressOf(intoOffset), length.convert(), offset) }
        if (n < 0) fail("read")
        return n.toInt()
    }

    override fun writeAt(offset: Long, from: ByteArray, fromOffset: Int, length: Int) {
        if (length == 0) return
        from.usePinned { pinned ->
            var done = 0
            while (done < length) {
                val n = pwrite(fd, pinned.addressOf(fromOffset + done), (length - done).convert(), offset + done)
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
        // not every filesystem can do it, and a full one fails here too
        if (!reserved) return fillWithZeros(size)
        if (ftruncate(fd, size) != 0) fail("extend")
    }

    override fun flush() {
        if (fsync(fd) != 0) fail("sync")
    }

    override fun close() {
        platform.posix.close(fd)
    }

    private fun fail(what: String): Nothing = throw IOException("cannot $what $path: ${strerror(errno)?.toKString()}")
}
