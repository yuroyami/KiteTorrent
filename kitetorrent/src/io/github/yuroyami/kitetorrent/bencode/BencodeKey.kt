// Copyright (c) 2026, yuroyami
// SPDX-License-Identifier: BSD-3-Clause

package io.github.yuroyami.kitetorrent.bencode

/**
 * A bencode dictionary key: an immutable run of bytes with content equality.
 *
 * Keys are byte strings, not text. A torrent's `piece layers` dictionary is keyed by
 * raw SHA-256 digests, and a DHT item can carry any bytes at all, so holding a key as
 * a [String] would turn every invalid UTF-8 sequence into the same replacement
 * character and merge keys that are different on the wire.
 *
 * Keys sort by unsigned byte value, which is the order BEP 3 requires in an encoded
 * dictionary.
 */
public class BencodeKey private constructor(private val bytes: ByteArray) : Comparable<BencodeKey> {

    private val hash = bytes.contentHashCode()

    /** Number of bytes in the key. */
    public val size: Int get() = bytes.size

    /** The key decoded as UTF-8. This is lossy when the key is not valid UTF-8. */
    public val text: String get() = bytes.decodeToString()

    /** A copy of the raw key bytes. */
    public fun toByteArray(): ByteArray = bytes.copyOf()

    /** The backing array itself, for the encoder. It must not be modified. */
    internal fun rawBytes(): ByteArray = bytes

    override fun compareTo(other: BencodeKey): Int {
        val a = bytes
        val b = other.bytes
        for (i in 0 until minOf(a.size, b.size)) {
            val d = (a[i].toInt() and 0xff) - (b[i].toInt() and 0xff)
            if (d != 0) return d
        }
        return a.size - b.size
    }

    override fun equals(other: Any?): Boolean =
        this === other || (other is BencodeKey && hash == other.hash && bytes.contentEquals(other.bytes))

    override fun hashCode(): Int = hash

    /** The text when every byte is printable ASCII, otherwise the bytes in hex. */
    override fun toString(): String =
        if (bytes.all { it in 0x20..0x7e }) text
        else bytes.joinToString("", prefix = "0x") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }

    public companion object {
        /** The key holding the UTF-8 bytes of [text]. */
        public fun of(text: String): BencodeKey = BencodeKey(text.encodeToByteArray())

        /** The key holding a copy of [bytes]. */
        public fun of(bytes: ByteArray): BencodeKey = BencodeKey(bytes.copyOf())
    }
}

/**
 * The contents of an [Entry.Dict]: a mutable map keyed by [BencodeKey], with overloads
 * that take a [String] for the usual case of a text key.
 */
public class BencodeMap private constructor(
    private val entriesByKey: MutableMap<BencodeKey, Entry>,
) : MutableMap<BencodeKey, Entry> by entriesByKey {

    public constructor() : this(LinkedHashMap())

    public operator fun get(key: String): Entry? = entriesByKey[BencodeKey.of(key)]

    public operator fun set(key: String, value: Entry) {
        entriesByKey[BencodeKey.of(key)] = value
    }

    public operator fun contains(key: String): Boolean = entriesByKey.containsKey(BencodeKey.of(key))

    public fun remove(key: String): Entry? = entriesByKey.remove(BencodeKey.of(key))

    override fun equals(other: Any?): Boolean = entriesByKey == other
    override fun hashCode(): Int = entriesByKey.hashCode()
    override fun toString(): String = entriesByKey.toString()
}
