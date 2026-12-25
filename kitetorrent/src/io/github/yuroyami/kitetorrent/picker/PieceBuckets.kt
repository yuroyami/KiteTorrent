// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.picker

import kotlin.random.Random

/**
 * The pieces that can be picked, in buckets by how soon they should be. This is what `m_pieces` and
 * `m_priority_boundaries` are in libtorrent. There all buckets share one array, and here each has
 * its own, so that a piece moves from any bucket to any other in one step.
 *
 * A piece is in the bucket of its *rank*, the lower the sooner, and there under its *group*, which
 * is for looking at some of a bucket only. Within a bucket the order means nothing.
 */
internal class PieceBuckets(private val numPieces: Int) {
    /** By key, which is rank and group in one. Null for those that were never used or are empty. */
    private var buckets = arrayOfNulls<IntArray>(0)
    private var sizes = IntArray(0)

    /** One bit for each key that has any pieces, to get past the others quickly. */
    private var used = LongArray(0)

    private val keyOf = IntArray(numPieces) { NOWHERE }
    private val position = IntArray(numPieces)

    /** Put [piece] into the bucket of [rank]. If that is negative it is in none. */
    fun put(piece: Int, rank: Int, group: Int) {
        val key = if (rank < 0) NOWHERE else rank * GROUPS + group
        val old = keyOf[piece]
        if (key == old) return
        if (old != NOWHERE) removeFrom(old, piece)
        keyOf[piece] = key
        if (key != NOWHERE) addTo(key, piece)
    }

    fun clear() {
        buckets = arrayOfNulls(0)
        sizes = IntArray(0)
        used = LongArray(0)
        keyOf.fill(NOWHERE)
    }

    private fun addTo(key: Int, piece: Int) {
        if (key >= buckets.size) {
            val capacity = maxOf(key + 1, buckets.size * 2)
            buckets = buckets.copyOf(capacity)
            sizes = sizes.copyOf(capacity)
            used = used.copyOf((capacity + 63) / 64)
        }
        val size = sizes[key]
        var bucket = buckets[key] ?: IntArray(4)
        if (size == bucket.size) bucket = bucket.copyOf(size * 2)
        buckets[key] = bucket
        bucket[size] = piece
        position[piece] = size
        sizes[key] = size + 1
        used[key shr 6] = used[key shr 6] or (1L shl (key and 63))
    }

    private fun removeFrom(key: Int, piece: Int) {
        val bucket = buckets[key]!!
        val size = sizes[key] - 1
        val last = bucket[size]
        val at = position[piece]
        bucket[at] = last
        position[last] = at
        sizes[key] = size
        if (size == 0) {
            buckets[key] = null
            used[key shr 6] = used[key shr 6] and (1L shl (key and 63)).inv()
        } else if (size * 4 <= bucket.size && bucket.size > 16) {
            // or each bucket would stay as large as it ever was, while all pieces move on
            buckets[key] = bucket.copyOf(bucket.size / 2)
        }
    }

    /**
     * Call [visit] for the pieces of all buckets, those of the lowest rank first, or of the highest
     * with [reverse], until it returns false. [groups] has a bit for each group to look at.
     *
     * Within a bucket the order is a new random one each time with [random]. Otherwise it is by
     * index, and that is for the pieces from [from] until [until]. There are none outside of them.
     */
    inline fun walk(groups: Int, reverse: Boolean, random: Random?, from: Int, until: Int, visit: (piece: Int) -> Boolean) {
        var key = if (reverse) previousUsed(buckets.size - 1) else nextUsed(0)
        while (key >= 0) {
            if (random != null) {
                if (groups shr key % GROUPS and 1 != 0) {
                    val bucket = buckets[key]!!
                    val size = sizes[key]
                    for (at in 0 until size) {
                        // One step of a shuffle at a time, so nothing is done for those that nobody gets to.
                        val piece = swap(bucket, at, random.nextInt(at, size))
                        if (!visit(piece)) return
                    }
                }
                key = if (reverse) previousUsed(key - 1) else nextUsed(key + 1)
            } else {
                val rank = key / GROUPS
                val some = sorted(rank, groups)
                if (some != null) {
                    for (i in some.indices) if (!visit(some[if (reverse) some.size - 1 - i else i])) return
                } else {
                    // there are many, so it does not take long to come across one
                    for (i in 0 until until - from) {
                        val piece = if (reverse) until - 1 - i else from + i
                        if (isIn(piece, rank, groups) && !visit(piece)) return
                    }
                }
                key = if (reverse) previousUsed(rank * GROUPS - 1) else nextUsed((rank + 1) * GROUPS)
            }
        }
    }

    fun isIn(piece: Int, rank: Int, groups: Int): Boolean {
        val key = keyOf[piece]
        return key != NOWHERE && key / GROUPS == rank && groups shr key % GROUPS and 1 != 0
    }

    private fun swap(bucket: IntArray, a: Int, b: Int): Int {
        val piece = bucket[b]
        val other = bucket[a]
        bucket[b] = other
        position[other] = b
        bucket[a] = piece
        position[piece] = a
        return piece
    }

    /** The pieces of [groups] in the bucket of [rank] by index. Null if there are too many to sort them. */
    private fun sorted(rank: Int, groups: Int): IntArray? {
        var count = 0
        for (group in 0 until GROUPS) if (groups shr group and 1 != 0) count += sizeOf(rank * GROUPS + group)
        if (count > MAX_TO_SORT) return null
        val out = IntArray(count)
        var at = 0
        for (group in 0 until GROUPS) {
            if (groups shr group and 1 == 0) continue
            val key = rank * GROUPS + group
            val size = sizeOf(key)
            if (size > 0) buckets[key]!!.copyInto(out, at, 0, size)
            at += size
        }
        out.sort()
        return out
    }

    private fun sizeOf(key: Int) = if (key < sizes.size) sizes[key] else 0

    /** The first key from [key] on that has pieces, or -1. */
    private fun nextUsed(key: Int): Int {
        var word = key shr 6
        if (word >= used.size) return -1
        var bits = used[word] and (-1L shl (key and 63))
        while (bits == 0L) {
            if (++word == used.size) return -1
            bits = used[word]
        }
        return word * 64 + bits.countTrailingZeroBits()
    }

    /** The last key up to [key] that has pieces, or -1. */
    private fun previousUsed(key: Int): Int {
        if (key < 0) return -1
        var word = key shr 6
        var bits = used[word] and (-1L ushr (63 - (key and 63)))
        while (bits == 0L) {
            if (--word < 0) return -1
            bits = used[word]
        }
        return word * 64 + 63 - bits.countLeadingZeroBits()
    }

    companion object {
        const val GROUPS = 4
        private const val NOWHERE = -1
        private const val MAX_TO_SORT = 512
    }
}
