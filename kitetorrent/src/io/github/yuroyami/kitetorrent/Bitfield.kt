// Derived from libtorrent 2.0.12: include/libtorrent/bitfield.hpp
// Copyright (c) 2008-2009, 2012-2019, Arvid Norberg
// Copyright (c) 2016-2018, Alden Torres
// Copyright (c) 2017, Falcosc
// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent

/**
 * A bitfield of arbitrary length. This is a pure-Kotlin port of libtorrent's
 * `bitfield` (bitfield.hpp). It tracks which pieces a peer has, and which we have.
 *
 * Stored MSB-first within each byte (bit 0 is `0x80` of byte 0), which is exactly
 * the on-the-wire layout of the BitTorrent `bitfield` message. [data] can therefore be
 * sent, and [assign] can read a received bitfield, with no reordering. libtorrent
 * reaches the same layout via network-byte-order 32-bit words; a byte array is the
 * simpler equivalent on the JVM/Native/JS, where we have no raw-pointer aliasing.
 *
 * ### Ownership
 * One owner at a time: it takes no lock, so calls must not overlap. In the session module each one
 * belongs to a torrent or to one of its peers, and what an application gets is a copy.
 */
public class Bitfield private constructor(
    private var bits: Int,
    private var buf: ByteArray,
    private val isFrozen: Boolean = false,
) {
    public constructor() : this(0, EMPTY)

    /** A bitfield of [bits] length, all zero (or all [value] if given). */
    public constructor(bits: Int, value: Boolean = false) : this(0, EMPTY) {
        resize(bits, value)
    }

    /**
     * This one for whoever may only read it. To change it throws an [IllegalStateException], and [copy]
     * makes one that can be changed.
     */
    public fun frozen(): Bitfield = if (isFrozen) this else Bitfield(bits, data(), isFrozen = true)

    /** Another one with the same bits, which can be changed. */
    public fun copy(): Bitfield = Bitfield(bits, data())

    private fun checkNotFrozen() = check(!isFrozen) { "this bitfield cannot be changed, but a copy of it can" }

    /** Number of bits in the bitfield. */
    public fun size(): Int = bits

    /** True if the bitfield has zero length. */
    public fun isEmpty(): Boolean = bits == 0

    /** Number of bytes backing the bits. */
    public fun numBytes(): Int = (bits + 7) / 8

    /** The backing bytes, ready to drop into a wire `bitfield` message. */
    public fun data(): ByteArray = if (bits == 0) EMPTY else buf.copyOf(numBytes())

    public operator fun get(index: Int): Boolean = getBit(index)

    public fun getBit(index: Int): Boolean {
        require(index in 0 until bits) { "bit index $index out of range [0,$bits)" }
        return (buf[index ushr 3].toInt() and (0x80 ushr (index and 7))) != 0
    }

    public fun setBit(index: Int) {
        checkNotFrozen()
        require(index in 0 until bits) { "bit index $index out of range [0,$bits)" }
        buf[index ushr 3] = (buf[index ushr 3].toInt() or (0x80 ushr (index and 7))).toByte()
    }

    public fun clearBit(index: Int) {
        checkNotFrozen()
        require(index in 0 until bits) { "bit index $index out of range [0,$bits)" }
        buf[index ushr 3] = (buf[index ushr 3].toInt() and (0x80 ushr (index and 7)).inv()).toByte()
    }

    public fun setBit(index: Int, value: Boolean) {
        if (value) setBit(index) else clearBit(index)
    }

    /** Number of bits set to 1. */
    public fun count(): Int {
        var c = 0
        val n = numBytes()
        for (i in 0 until n) c += (buf[i].toInt() and 0xff).countOneBits()
        return c
    }

    /** True if every bit is 1. */
    public fun allSet(): Boolean = bits != 0 && count() == bits

    /** True if no bit is 1. */
    public fun noneSet(): Boolean {
        val n = numBytes()
        for (i in 0 until n) if (buf[i].toInt() != 0) return false
        return true
    }

    /** How many bits are set both here and in [other]. */
    internal fun countCommon(other: Bitfield): Int {
        var c = 0
        for (i in 0 until minOf(numBytes(), other.numBytes())) {
            c += (buf[i].toInt() and other.buf[i].toInt() and 0xff).countOneBits()
        }
        return c
    }

    /** The first bit from [from] on that is set both here and in [other], or -1. */
    internal fun nextCommon(other: Bitfield, from: Int): Int {
        val end = minOf(numBytes(), other.numBytes())
        var mask = 0xff ushr (from and 7)
        for (i in from ushr 3 until end) {
            val common = buf[i].toInt() and other.buf[i].toInt() and mask
            if (common != 0) return i * 8 + common.countLeadingZeroBits() - 24
            mask = 0xff
        }
        return -1
    }

    /** The last bit up to [from] that is set both here and in [other], or -1. */
    internal fun previousCommon(other: Bitfield, from: Int): Int {
        if (from < 0) return -1
        val last = minOf(numBytes(), other.numBytes()) - 1
        var mask = if (from ushr 3 > last) 0xff else 0xff00 ushr ((from and 7) + 1) and 0xff
        for (i in minOf(from ushr 3, last) downTo 0) {
            val common = buf[i].toInt() and other.buf[i].toInt() and mask
            if (common != 0) return i * 8 + 7 - common.countTrailingZeroBits()
            mask = 0xff
        }
        return -1
    }

    /** Index of the first set (1) bit, or -1 if none. */
    public fun findFirstSet(): Int {
        for (i in 0 until bits) if (getBit(i)) return i
        return -1
    }

    /** Index of the last cleared (0) bit, or -1 if every bit is set. */
    public fun findLastClear(): Int {
        for (i in bits - 1 downTo 0) if (!getBit(i)) return i
        return -1
    }

    /** Set every bit to 1 (trailing bits in the final byte are left clear). */
    public fun setAll() {
        checkNotFrozen()
        if (bits == 0) return
        buf.fill(0xFF.toByte(), 0, numBytes())
        clearTrailingBits()
    }

    /** Set every bit to 0. */
    public fun clearAll() {
        checkNotFrozen()
        if (bits == 0) return
        buf.fill(0, 0, numBytes())
    }

    /** Drop all bits, making the bitfield empty. */
    public fun clear() {
        checkNotFrozen()
        bits = 0
        buf = EMPTY
    }

    /** Resize to [newBits] length; bits added on growth take [value]. */
    public fun resize(newBits: Int, value: Boolean = false) {
        checkNotFrozen()
        require(newBits >= 0)
        if (newBits == 0) { clear(); return }
        val newBytes = (newBits + 7) / 8
        val old = buf
        val oldBits = bits
        val nb = ByteArray(newBytes)
        old.copyInto(nb, 0, 0, minOf(old.size, newBytes))
        if (value) {
            // fill new whole bytes
            val firstNewByte = (oldBits + 7) / 8
            for (i in firstNewByte until newBytes) nb[i] = 0xFF.toByte()
            // fill the partial bits between oldBits and the byte boundary
            var i = oldBits
            buf = nb // so setBit works against the new buffer
            bits = newBits
            val boundary = minOf(firstNewByte * 8, newBits)
            while (i < boundary) { setBit(i); i++ }
            clearTrailingBits()
            return
        }
        buf = nb
        bits = newBits
        clearTrailingBits()
    }

    /** Copy [bitCount] bits from [bytes] (rounded up to whole bytes). */
    public fun assign(bytes: ByteArray, bitCount: Int) {
        resize(bitCount)
        if (bitCount > 0) {
            bytes.copyInto(buf, 0, 0, (bitCount + 7) / 8)
            clearTrailingBits()
        }
    }

    private fun clearTrailingBits() {
        val rem = bits and 7
        if (rem != 0) {
            val lastByte = numBytes() - 1
            val mask = (0xFF shl (8 - rem)) and 0xFF
            buf[lastByte] = (buf[lastByte].toInt() and mask).toByte()
        }
    }

    override fun equals(other: Any?): Boolean {
        if (other !is Bitfield) return false
        if (bits != other.bits) return false
        val n = numBytes()
        for (i in 0 until n) if (buf[i] != other.buf[i]) return false
        return true
    }

    override fun hashCode(): Int = bits * 31 + data().contentHashCode()

    override fun toString(): String = buildString(bits) {
        for (i in 0 until bits) append(if (getBit(i)) '1' else '0')
    }

    public companion object {
        private val EMPTY = ByteArray(0)

        /** Build a bitfield from raw wire bytes carrying [bitCount] bits. */
        public fun fromBytes(bytes: ByteArray, bitCount: Int): Bitfield {
            val bf = Bitfield()
            bf.assign(bytes, bitCount)
            return bf
        }
    }
}
