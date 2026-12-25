// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.session.disk

/** A set of byte positions, kept as ranges that neither touch nor overlap, in order. */
internal class ByteRanges {
    /** Start and end (exclusive) of each range, one after the other. */
    private var bounds = IntArray(2)
    private var used = 0

    val isEmpty: Boolean get() = used == 0

    /** The last position plus one, or 0. */
    val end: Int get() = if (used == 0) 0 else bounds[used - 1]

    fun add(from: Int, to: Int) {
        if (from >= to) return
        var first = 0
        while (first < used && bounds[first + 1] < from) first += 2
        var next = first
        var start = from
        var stop = to
        while (next < used && bounds[next] <= to) {
            start = minOf(start, bounds[next])
            stop = maxOf(stop, bounds[next + 1])
            next += 2
        }
        replace(first, next, intArrayOf(start, stop))
    }

    fun remove(from: Int, to: Int) {
        if (from >= to) return
        var first = 0
        while (first < used && bounds[first + 1] <= from) first += 2
        var next = first
        var rest = IntArray(0)
        while (next < used && bounds[next] < to) {
            if (bounds[next] < from) rest += intArrayOf(bounds[next], from)
            if (bounds[next + 1] > to) rest += intArrayOf(to, bounds[next + 1])
            next += 2
        }
        replace(first, next, rest)
    }

    private fun replace(first: Int, next: Int, by: IntArray) {
        val size = used - (next - first) + by.size
        val out = if (size > bounds.size) IntArray(maxOf(size, bounds.size * 2)) else bounds
        bounds.copyInto(out, first + by.size, next, used)
        if (out !== bounds) bounds.copyInto(out, 0, 0, first)
        by.copyInto(out, first)
        bounds = out
        used = size
    }

    /** How many positions from [at] on are in the set, or, as a negative number, how many are not. At most [limit]. */
    fun runAt(at: Int, limit: Int): Int {
        for (i in 0 until used step 2) {
            if (at < bounds[i]) return -minOf(limit, bounds[i] - at)
            if (at < bounds[i + 1]) return minOf(limit, bounds[i + 1] - at)
        }
        return -limit
    }

    fun toList(): List<Int> = bounds.take(used)

    fun copy(): ByteRanges = ByteRanges().also {
        it.bounds = bounds.copyOf()
        it.used = used
    }
}
