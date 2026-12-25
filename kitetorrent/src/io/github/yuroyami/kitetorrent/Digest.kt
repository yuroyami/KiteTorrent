// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent

/**
 * A hash or an identifier of a fixed size. The bytes are in network order, as on the wire and in
 * torrent files. It never changes.
 *
 * Each kind is a class of its own, so the compiler does not take one for another: [Sha1Hash] and
 * [Sha256Hash] for hashes, and [PeerId]. Two of different kinds are never equal.
 */
public sealed class Digest(internal val bytes: ByteArray) {
    /** The size in bytes. */
    public val size: Int get() = bytes.size

    /** Byte [i], from 0 to 255. */
    public operator fun get(i: Int): Int = bytes[i].toInt() and 0xff

    /** A copy of the bytes. */
    public fun toByteArray(): ByteArray = bytes.copyOf()

    /** The bytes as lowercase hexadecimal digits. */
    public fun toHex(): String = Hex.encode(bytes)

    /** True if every byte is zero, which stands for "not known" in many places. */
    public fun isAllZeros(): Boolean = bytes.all { it == 0.toByte() }

    override fun equals(other: Any?): Boolean =
        this === other || other is Digest && this::class == other::class && bytes.contentEquals(other.bytes)

    override fun hashCode(): Int = bytes.contentHashCode()

    override fun toString(): String = toHex()

    internal fun compareBytes(other: Digest): Int {
        for (i in bytes.indices) {
            val difference = this[i] - other[i]
            if (difference != 0) return difference
        }
        return 0
    }

    internal companion object {
        /** A copy of the [size] bytes at [offset]. */
        fun cut(bytes: ByteArray, offset: Int, size: Int, what: String): ByteArray {
            require(offset >= 0 && offset <= bytes.size - size) { "$what has $size bytes, and there are ${bytes.size - offset}" }
            return bytes.copyOfRange(offset, offset + size)
        }

        fun decode(hex: String, size: Int, what: String): ByteArray {
            require(hex.length == size * 2) { "$what has ${size * 2} hexadecimal digits, not ${hex.length}" }
            return Hex.decode(hex)
        }
    }
}

/**
 * 20 bytes: a SHA-1 hash, such as the info-hash and the piece hashes of a v1 torrent. The
 * identifiers of the DHT (`io.github.yuroyami.kitetorrent.dht.NodeId`) are of this type as well,
 * because they and the info-hashes lie in one space and are compared with each other. That is what
 * the bit operations are for.
 */
public class Sha1Hash private constructor(bytes: ByteArray) : Digest(bytes), Comparable<Sha1Hash> {
    public infix fun xor(other: Sha1Hash): Sha1Hash = Sha1Hash(ByteArray(SIZE) { (this[it] xor other[it]).toByte() })
    public infix fun and(other: Sha1Hash): Sha1Hash = Sha1Hash(ByteArray(SIZE) { (this[it] and other[it]).toByte() })
    public infix fun or(other: Sha1Hash): Sha1Hash = Sha1Hash(ByteArray(SIZE) { (this[it] or other[it]).toByte() })
    public fun inv(): Sha1Hash = Sha1Hash(ByteArray(SIZE) { this[it].inv().toByte() })

    /** As one unsigned number, with the first byte as the highest one. */
    override fun compareTo(other: Sha1Hash): Int = compareBytes(other)

    /** How many of the first bits are zero. */
    public fun countLeadingZeroes(): Int {
        val first = bytes.indexOfFirst { it != 0.toByte() }
        return if (first < 0) SIZE * 8 else first * 8 + this[first].countLeadingZeroBits() - 24
    }

    /** Moved to the left by [bits], with zeros coming in on the right. */
    public fun shl(bits: Int): Sha1Hash {
        require(bits >= 0)
        fun at(i: Int) = if (i < SIZE) this[i] else 0
        return Sha1Hash(ByteArray(SIZE) {
            val i = it + bits / 8
            ((at(i) shl bits % 8) or (at(i + 1) shr 8 - bits % 8)).toByte()
        })
    }

    /** Moved to the right by [bits], with zeros coming in on the left. */
    public fun shr(bits: Int): Sha1Hash {
        require(bits >= 0)
        fun at(i: Int) = if (i >= 0) this[i] else 0
        return Sha1Hash(ByteArray(SIZE) {
            val i = it - bits / 8
            ((at(i) shr bits % 8) or (at(i - 1) shl 8 - bits % 8)).toByte()
        })
    }

    public companion object {
        public const val SIZE: Int = 20

        /** All bits zero. */
        public val ZERO: Sha1Hash = Sha1Hash(ByteArray(SIZE))

        /** All bits one. */
        public val MAX: Sha1Hash = Sha1Hash(ByteArray(SIZE) { -1 })

        /** Exactly the [bytes]. */
        public fun of(bytes: ByteArray): Sha1Hash {
            require(bytes.size == SIZE) { "a SHA-1 hash has $SIZE bytes, not ${bytes.size}" }
            return Sha1Hash(bytes.copyOf())
        }

        /** The 20 bytes at [offset] in [bytes]. */
        public fun of(bytes: ByteArray, offset: Int): Sha1Hash = Sha1Hash(cut(bytes, offset, SIZE, "a SHA-1 hash"))

        /** From 40 hexadecimal digits. */
        public fun fromHex(hex: String): Sha1Hash = Sha1Hash(decode(hex, SIZE, "a SHA-1 hash"))
    }
}

/** 32 bytes: a SHA-256 hash, such as the info-hash and the piece hashes of a v2 torrent. */
public class Sha256Hash private constructor(bytes: ByteArray) : Digest(bytes), Comparable<Sha256Hash> {
    /** As one unsigned number, with the first byte as the highest one. */
    override fun compareTo(other: Sha256Hash): Int = compareBytes(other)

    /**
     * The first 20 bytes. Handshakes, trackers and the DHT have room for no more, so there they stand
     * for the info-hash of a v2 torrent (BEP 52).
     */
    public fun truncated(): Sha1Hash = Sha1Hash.of(bytes, 0)

    public companion object {
        public const val SIZE: Int = 32

        /** All bits zero. */
        public val ZERO: Sha256Hash = Sha256Hash(ByteArray(SIZE))

        /** Exactly the [bytes]. */
        public fun of(bytes: ByteArray): Sha256Hash {
            require(bytes.size == SIZE) { "a SHA-256 hash has $SIZE bytes, not ${bytes.size}" }
            return Sha256Hash(bytes.copyOf())
        }

        /** The 32 bytes at [offset] in [bytes]. */
        public fun of(bytes: ByteArray, offset: Int): Sha256Hash = Sha256Hash(cut(bytes, offset, SIZE, "a SHA-256 hash"))

        /** From 64 hexadecimal digits. */
        public fun fromHex(hex: String): Sha256Hash = Sha256Hash(decode(hex, SIZE, "a SHA-256 hash"))
    }
}

/**
 * The 20 bytes with which a client names itself to peers and trackers. It is made up and not a
 * hash: the first bytes tell which client it is, and the rest is random. See [generatePeerId].
 */
public class PeerId private constructor(bytes: ByteArray) : Digest(bytes), Comparable<PeerId> {
    /** As one unsigned number, with the first byte as the highest one. */
    override fun compareTo(other: PeerId): Int = compareBytes(other)

    public companion object {
        public const val SIZE: Int = 20

        /** Exactly the [bytes]. */
        public fun of(bytes: ByteArray): PeerId {
            require(bytes.size == SIZE) { "a peer id has $SIZE bytes, not ${bytes.size}" }
            return PeerId(bytes.copyOf())
        }

        /** The 20 bytes at [offset] in [bytes]. */
        public fun of(bytes: ByteArray, offset: Int): PeerId = PeerId(cut(bytes, offset, SIZE, "a peer id"))
    }
}
