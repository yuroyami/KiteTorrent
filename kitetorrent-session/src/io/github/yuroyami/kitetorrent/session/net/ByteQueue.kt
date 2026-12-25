// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.net

/** A first-in first-out queue of bytes in one circular array. Not safe for use from several threads. */
internal class ByteQueue {
    private var buffer = EMPTY_BYTES
    private var head = 0

    var size = 0
        private set

    fun add(bytes: ByteArray) {
        if (bytes.isEmpty()) return
        if (size + bytes.size > buffer.size) grow(size + bytes.size)
        val tail = (head + size) % buffer.size
        val first = minOf(bytes.size, buffer.size - tail)
        bytes.copyInto(buffer, tail, 0, first)
        bytes.copyInto(buffer, 0, first, bytes.size)
        size += bytes.size
    }

    /** Move up to [max] bytes to [dest] from [offset] on, and return how many there were. */
    fun take(dest: ByteArray, offset: Int, max: Int): Int {
        val n = minOf(max, size)
        if (n <= 0) return 0
        val first = minOf(n, buffer.size - head)
        buffer.copyInto(dest, offset, head, head + first)
        buffer.copyInto(dest, offset + first, 0, n - first)
        size -= n
        head = if (size == 0) 0 else (head + n) % buffer.size
        return n
    }

    fun take(n: Int): ByteArray = ByteArray(minOf(n, size)).also { take(it, 0, it.size) }

    private fun grow(needed: Int) {
        val next = ByteArray(maxOf(needed, buffer.size * 2, 1024))
        val kept = size
        take(next, 0, kept)
        buffer = next
        head = 0
        size = kept
    }
}
