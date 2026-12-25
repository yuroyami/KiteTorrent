// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.disk

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.StandardCopyOption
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

    /** Java can only make a file longer without reserving anything, so the space is really written. */
    override fun reserve(size: Long) = fillWithZeros(size)

    override fun truncate(size: Long) = file.setLength(size)

    override fun flush() = file.fd.sync()

    override fun close() = file.close()
}
