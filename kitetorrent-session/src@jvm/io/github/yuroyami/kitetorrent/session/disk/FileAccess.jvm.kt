// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.disk

import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.concurrent.TimeUnit

internal actual fun isLink(path: String): Boolean = Files.isSymbolicLink(File(path).toPath())

internal actual fun fingerprintOf(path: String): String? {
    val file = File(path).toPath()
    return try {
        if ("unix" in file.fileSystem.supportedFileAttributeViews()) {
            val all = Files.readAttributes(file, "unix:size,ino,lastModifiedTime,isRegularFile")
            if (all["isRegularFile"] != true) null else "${all["size"]} ${(all["lastModifiedTime"] as FileTime).to(TimeUnit.NANOSECONDS)} ${all["ino"]}"
        } else {
            val basic = Files.readAttributes(file, BasicFileAttributes::class.java)
            if (!basic.isRegularFile) null else "${basic.size()} ${basic.lastModifiedTime().to(TimeUnit.NANOSECONDS)} ${file.toRealPath()}"
        }
    } catch (_: IOException) {
        null
    }
}

internal actual fun replaceFile(from: String, to: String) {
    Files.move(File(from).toPath(), File(to).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
}

internal actual fun createDirectories(path: String) {
    val directory = File(path)
    if (!directory.mkdirs() && !directory.isDirectory) throw IOException("cannot create the directory $path")
}

/** A `RandomAccessFile` would keep everybody on Windows from deleting or moving the file while it is open. */
internal actual fun openFile(path: String, readOnly: Boolean): FileAccess = object : FileAccess {
    private val file = File(path).toPath().let {
        // Linux opens a directory for reading
        if (Files.isDirectory(it)) throw IOException("$path is a directory")
        if (readOnly) FileChannel.open(it, READ) else FileChannel.open(it, READ, WRITE, CREATE)
    }

    override fun readAt(offset: Long, into: ByteArray, intoOffset: Int, length: Int): Int =
        file.read(ByteBuffer.wrap(into, intoOffset, length), offset).coerceAtLeast(0)

    override fun writeAt(offset: Long, from: ByteArray, fromOffset: Int, length: Int) {
        if (readOnly) throw IOException("$path is open for reading only")
        val rest = ByteBuffer.wrap(from, fromOffset, length)
        while (rest.hasRemaining()) file.write(rest, offset + rest.position() - fromOffset)
    }

    override fun length(): Long = file.size()

    /** Java can only make a file longer without reserving anything, so the space is really written. */
    override fun reserve(size: Long) = fillWithZeros(size)

    override fun truncate(size: Long) {
        file.truncate(size)
    }

    override fun flush() = file.force(true)

    override fun close() = file.close()
}
